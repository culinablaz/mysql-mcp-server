// Setup UI for safer-sql-mcp, on Web Awesome components served from the jar. No inline code (the
// page's CSP forbids it), and text is only ever set with textContent, so nothing from the config or
// from the agent can become markup.
import { registerIconLibrary, setBasePath } from '/wa/webawesome.js';
import '/wa/components/button/button.js';
import '/wa/components/checkbox/checkbox.js';
import '/wa/components/code-highlighter/code-highlighter.js';
import '/wa/components/copy-button/copy-button.js';
import '/wa/components/details/details.js';
import '/wa/components/dialog/dialog.js';
import '/wa/components/dropdown/dropdown.js';
import '/wa/components/dropdown-item/dropdown-item.js';
import '/wa/components/icon/icon.js';
import '/wa/components/input/input.js';
import '/wa/components/option/option.js';
import '/wa/components/select/select.js';
import '/wa/components/spinner/spinner.js';
import '/wa/components/switch/switch.js';
import '/wa/components/tag-input/tag-input.js';
import '/wa/components/textarea/textarea.js';
import { addressDiffers, defaultPort, schemaList, typeOf } from '/connection.js';

// Components load their extras (code grammars) from here.
setBasePath('/wa');
// Icons come from the jar too: the default library would load them from a CDN, and the built-in
// system icons are data: URLs that the CSP's connect-src refuses.
const svgColor = svg => svg.setAttribute('fill', 'currentColor');
registerIconLibrary('default', { resolver: name => `/icons/${name}.svg`, mutator: svgColor });
registerIconLibrary('system', { resolver: name => `/icons/system/${name}.svg`, mutator: svgColor });

const dark = matchMedia('(prefers-color-scheme: dark)');
const applyScheme = () => document.documentElement.classList.toggle('wa-dark', dark.matches);
dark.addEventListener('change', applyScheme);
applyScheme();

const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));
const TOKEN_KEY = 'safer-sql-setup-token';
const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;

let token = null;
let state = null;
let view = 'connections';
let openedFor = null; // the proposal this tab was opened to review
let openedForChange = null; // the change this window was opened to approve
let closing = false; // the Close button was pressed, so the window lets the server go
const tested = new Map(); // connection name -> last test result in this page
const changeView = { id: null, timer: null, poll: null, arming: null, armed: false, deadline: 0, total: 0, data: null, words: null, split: false, full: false, misses: 0 };
const wiz = { original: null, existing: null, tested: null, proposal: null, schemas: [], start: null, failed: false, saveAnyway: false, edits: '' };
let settingsStart = '';
const ESCALATION_NOTES = {
  access: 'Lets the agent change more than before.',
  schemas: 'Lets the agent reach more databases.',
  sslMode: 'Less encryption: the login and data are easier to intercept on the network.',
  allowPublicKeyRetrieval: 'Without TLS, a fake server could ask for the password in a form it can read. Only for local databases.',
  denyTableData: 'Lets the agent read rows it could not read before.',
  maskColumns: 'Lets the agent see values that were masked.',
};
const COMMAND_NOTE = 'Runs on your computer when you test or save. Read it first.';
const FIELD_LABELS = {
  description: 'Description', type: 'Database type', host: 'Host', port: 'Port', tunnel: 'Tunnel command', user: 'User', database: 'Default database',
  access: 'Access', schemas: 'Databases allowed', sslMode: 'Encryption (TLS)', allowPublicKeyRetrieval: 'Public key retrieval',
  denyTableData: 'Tables whose rows are blocked', maskColumns: 'Masked columns',
  privacyReviewed: 'Privacy review done', confirmChanges: 'Before a change', limits: 'Limits', name: 'Name',
  allowDrop: 'DROP and TRUNCATE', allowCall: 'Stored procedures', requireReadOnlyGrants: 'Refuse an account that can write',
};

// ------------------------------------------------------------------ helpers

function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v === null || v === undefined || v === false) continue;
    if (k === 'class') node.className = v;
    else if (k === 'text') node.textContent = v;
    else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
    else node.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children.flat()) {
    if (c !== null && c !== undefined && c !== false) node.append(c instanceof Node ? c : String(c));
  }
  return node;
}

function toast(message, kind) {
  const t = el('div', { class: 'toast' + (kind === 'err' ? ' err' : ''), role: 'status', text: message });
  $('#toasts').append(t);
  setTimeout(() => t.remove(), kind === 'err' ? 7000 : 3500);
}

function storageGet(key) {
  try { return sessionStorage.getItem(key); } catch { return null; }
}

function storageSet(key, value) {
  try {
    if (value === null) sessionStorage.removeItem(key);
    else sessionStorage.setItem(key, value);
  } catch { /* private mode: the page still works until it is reloaded */ }
}

function article(word) {
  return /^[AEIOUaeiou]/.test(String(word || '')) ? 'an' : 'a';
}

function accessOf(c) {
  return c.access || 'read-only';
}

function passwordText(p) {
  switch (p.kind) {
    case 'none': return 'none';
    case 'file': return p.managed ? 'saved on this computer' : 'file ' + p.path;
    case 'env': return 'environment variable ' + p.name;
    case 'cmd': return 'from a command';
    case 'plain': return 'plain text in config.yaml';
    default: return 'invalid reference';
  }
}

/** Asks a yes/no question in a dialog; resolves true for yes. */
function ask(title, text, yesLabel, noLabel) {
  const d = $('#confirm');
  $('#confirm-title').textContent = title;
  $('#confirm-text').textContent = text;
  $('#confirm-yes').textContent = yesLabel;
  $('#confirm-no').textContent = noLabel || 'Cancel';
  return new Promise(resolve => {
    let answer = false;
    const yes = () => { answer = true; d.open = false; };
    const no = () => { d.open = false; };
    const done = (ev) => {
      if (ev.target !== d) return;
      $('#confirm-yes').removeEventListener('click', yes);
      $('#confirm-no').removeEventListener('click', no);
      d.removeEventListener('wa-after-hide', done);
      resolve(answer);
    };
    $('#confirm-yes').addEventListener('click', yes);
    $('#confirm-no').addEventListener('click', no);
    d.addEventListener('wa-after-hide', done);
    d.open = true;
  });
}

// ------------------------------------------------------------------ API

class SignedOut extends Error {}

async function api(method, path, body) {
  const opts = { method, headers: { Authorization: 'Bearer ' + token }, cache: 'no-store' };
  if (method !== 'GET') {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body || {});
  }
  let res;
  try {
    res = await fetch(path, opts);
  } catch {
    throw new Error('The setup page is not running any more. Ask your agent to open it again, or run safer-sql-mcp.');
  }
  let data = {};
  try { data = await res.json(); } catch { /* empty body */ }
  if (res.status === 401) {
    storageSet(TOKEN_KEY, null);
    showView('signedout');
    throw new SignedOut(data.error || 'Not signed in.');
  }
  if (res.status === 409 && data.unconfirmed) {
    // The file was changed elsewhere while the page was open: show what waits.
    api('GET', '/api/state').then(s => { state = s; renderConnections(); }).catch(() => {});
  }
  if (!res.ok) throw new Error(data.error || 'Request failed (' + res.status + ').');
  return data;
}

async function signIn() {
  const m = /(?:^#|&)code=([A-Za-z0-9_-]+)/.exec(location.hash);
  const p = /(?:^#|&)proposal=([0-9a-f]+)/.exec(location.hash);
  if (p) openedFor = p[1];
  const ch = /(?:^#|&)change=([0-9a-f]+)/.exec(location.hash);
  if (ch) openedForChange = ch[1];
  if (m) {
    // Drop the code from the address bar and history; it only works once anyway.
    history.replaceState(null, '', location.pathname);
    try {
      const res = await fetch('/api/session', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ code: m[1] }),
      });
      if (res.ok) {
        token = (await res.json()).token;
        storageSet(TOKEN_KEY, token);
        return true;
      }
    } catch { /* fall through */ }
  }
  token = storageGet(TOKEN_KEY);
  return !!token;
}

/**
 * Holds one request open for as long as this window is open: the server stops a few seconds after the
 * last window lets go, so closing the window is all it takes to stop it. A reload lets go only briefly.
 */
async function holdWindow() {
  let failures = 0;
  while (!closing) {
    try {
      const res = await fetch('/api/window', { headers: { Authorization: 'Bearer ' + token }, cache: 'no-store' });
      if (!res.ok || !res.body) return;
      failures = 0;
      const reader = res.body.getReader();
      while (!(await reader.read()).done) { /* a line every few seconds */ }
    } catch { /* the connection dropped, or the server stopped */ }
    if (closing) return;
    if (++failures >= 3) {
      showView('stopped');
      return;
    }
    await new Promise(resolve => setTimeout(resolve, 1000));
  }
}

async function refresh() {
  state = await api('GET', '/api/state');
  render();
}

/** "Saved x." plus what happens next, and any problem the running server had with it. */
function savedMessage(what, r, instead) {
  const problems = Object.entries((r && r.problems) || {});
  if (problems.length) {
    toast('Saved, but the server could not load ' + problems.map(([k, v]) => k + ': ' + v).join('; '), 'err');
    return;
  }
  toast(what + (instead ? instead : state && state.hosted ? ' The agent can use it now.' : ' A running server picks it up within a few seconds.'));
}

// ------------------------------------------------------------------ views

let firstRun = false; // the page opened without any connection
const SIGNED_IN = ['connections', 'edit', 'change', 'editor', 'settings'];

function showView(name) {
  for (const v of $$('.view')) v.hidden = v.id !== 'view-' + name;
  const signedIn = SIGNED_IN.includes(name);
  document.body.classList.toggle('signed-out', !signedIn);
  document.body.classList.toggle('asking', name === 'change');
  $('#main').scrollTop = 0;
  if (!signedIn) return;
  if (name !== 'change') stopChangeTimers();
  view = name;
  for (const a of $$('#nav a')) {
    const on = a.dataset.view === (name === 'edit' ? 'connections' : name);
    a.classList.toggle('active', on);
    if (on) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current');
  }
}

/** Leaves the form only after asking, when it holds something unsaved. */
async function leaveTo(name) {
  if (!(await mayLeave())) return;
  if (view === 'edit') closeWizard();
  if (view === 'settings') renderSettings();
  showView(name);
}

async function mayLeave() {
  const lost = view === 'edit' && formChanges().length ? 'What you typed for this connection is lost.'
    : view === 'settings' && !$('#settings-bar').hidden ? 'The settings you changed go back to what they were.' : null;
  return !lost || ask('Leave without saving?', lost, 'Discard changes', 'Keep editing');
}

function render() {
  renderConnections();
  renderEditor();
  if ($('#settings-bar').hidden) renderSettings(); // what is typed there stays until it is saved or discarded
  $('#nav-change').hidden = !state.change;
}

// ------------------------------------------------------------------ connections

const count = (n, one, many) => n.toLocaleString('en') + ' ' + (n === 1 ? one : many || one + 's');
const asksFirst = c => c.confirmChanges !== false;

/** Read, write and schema as three marks: solid runs at once, dashed asks first, faint is not allowed. */
function ladder(access, asks) {
  const level = { 'read-only': 1, 'read-write': 2, ddl: 3 }[access] || 1;
  return el('span', { class: 'ladder', 'aria-hidden': 'true' },
    ['R', 'W', 'S'].map((letter, i) => el('i', { class: i >= level ? 'off' : i > 0 && asks ? 'ask' : 'on', text: letter })));
}

function accessWords(c) {
  return { 'read-only': 'Reads only', 'read-write': 'Reads and writes', ddl: 'Reads, writes, schema' }[accessOf(c)] || accessOf(c);
}

/** The main safety feature, in the same words and shape wherever a connection that can write is shown. */
const askChip = asks => el('span', { class: asks ? 'chip' : 'chip loud', text: asks ? 'Asks you first' : 'Runs without asking' });

function protectionWords(c) {
  const out = [];
  if ((c.maskColumns || []).length) out.push(count(c.maskColumns.length, 'masked column'));
  if ((c.denyTableData || []).length) out.push(count(c.denyTableData.length, 'blocked table'));
  return out.join(', ');
}

/** The first few names, and how many more. */
const some = (list, n) => (list.length > n ? list.slice(0, n).join(', ') + ' and ' + (list.length - n) + ' more'
  : [list.slice(0, -1).join(', '), ...list.slice(-1)].filter(Boolean).join(' and '));

function notice(kind, text, label, onClick) {
  const b = label ? el('wa-button', { size: 's', appearance: 'outlined', text: label }) : null;
  if (b) b.addEventListener('click', () => onClick(b));
  return el('div', { class: 'notice ' + kind }, el('p', {}, text), b);
}

function renderConnections() {
  const out = [];
  if (state.loadError) out.push(notice('err', state.loadError + ' This page will not change the file until it is fixed.'));
  if (state.change) {
    out.push(notice('wait', state.change.runSeconds > 0 ? 'Your agent asks to let a slow query on ' + state.change.connection + ' run longer.'
      : 'Your agent waits for your answer to ' + article(state.change.statementType) + ' ' + state.change.statementType + ' on ' + state.change.connection + '.',
    'Look at it', () => showChange(state.change.id)));
  }
  if (state.proposal) {
    out.push(notice('wait', state.proposal.edit ? 'Your agent proposes changes to ' + state.proposal.name + '.'
      : 'Your agent proposes a new connection, ' + state.proposal.name + '.', 'Look at it', () => reviewProposal(state.proposal)));
  }
  const u = state.unconfirmed;
  if (u) {
    out.push(notice('wait', 'config.yaml was changed outside this page. ' + (u.changes.length === 1 ? 'One change gives' : u.changes.length + ' changes give')
      + ' the agent more and ' + (u.changes.length === 1 ? 'is' : 'are') + ' on hold. Until you decide, this page can’t save.', 'Look at them', () => { $('#edited-dialog').open = true; }));
    renderEdited();
  } else {
    $('#edited-dialog').open = false;
  }
  for (const w of state.warnings || []) if (!/password is plain text/.test(w)) out.push(notice('warn', w));
  const plain = state.connections.filter(x => x.password.kind === 'plain');
  if (plain.length) {
    const one = plain.length === 1;
    out.push(notice('warn', one ? 'The password of ' + plain[0].name + ' is written in config.yaml as plain text.'
      : count(plain.length, 'password') + ' are written in config.yaml as plain text: ' + plain.map(c => c.name).join(', ') + '.',
    u ? null : one ? 'Move it to its own file' : 'Move them to their own files', b => movePasswords(plain, b)));
  }
  const none = state.connections.length === 0;
  if (none) firstRun = true;
  else if (firstRun && !state.client.clients.some(x => x.state === 'added')) {
    out.unshift(notice('wait', 'One step left: add this server to your editor, so your agent can use ' + state.connections[0].name + '.', 'Open Editors', () => leaveTo('editor')));
  }
  else if (firstRun) out.unshift(notice('wait', 'All set. Restart your editor, then ask your agent something, for example “Which tables are in ' + state.connections[0].name + '?”'));
  $('#notices').replaceChildren(...out);

  $('#empty').hidden = !none;
  $('#list').hidden = none;
  $('#add-btn').hidden = none;
  $('#filter').hidden = state.connections.length < 9;
  const found = state.client.clients.filter(c => c.found).map(c => c.label);
  $('#empty-editors').textContent = found.length ? 'Found on this computer: ' + found.join(', ') + '.' : 'Claude Code, Cursor, VS Code, Codex and others.';
  const mark = cls => el('span', { class: 'ladder' }, el('i', { class: cls, text: 'W' }));
  $('#access-key').replaceChildren(el('span', {}, 'Read, Write, Schema:'),
    el('span', {}, mark('on'), 'runs at once'), el('span', {}, mark('ask'), 'asks you first'), el('span', {}, mark('off'), 'not allowed'));
  renderRows();
}

async function movePasswords(list, btn) {
  btn.loading = true;
  try {
    let r;
    for (const c of list) {
      r = await api('PUT', '/api/connections/' + encodeURIComponent(c.name),
        { connection: connectionFromSaved(c), secret: { mode: 'file', password: '', envName: '' }, original: c.name });
    }
    savedMessage('Moved. config.yaml no longer holds ' + (list.length === 1 ? 'the password of ' + list[0].name : 'these passwords') + '.', r);
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  } finally {
    btn.loading = false;
    await refresh();
    focusRow(list[0].name);
  }
}

function renderRows() {
  const q = ($('#filter').value || '').trim().toLowerCase();
  const rows = state.connections.filter(c => !q || (c.name + ' ' + (c.description || '')).toLowerCase().includes(q));
  const focused = document.activeElement && document.activeElement.dataset && document.activeElement.dataset.conn;
  $('#rows').replaceChildren(...rows.map(row));
  if (focused) focusRow(focused);
  $('#rows').hidden = rows.length === 0;
  $('#no-match').hidden = rows.length > 0;
}

/** Puts focus on a connection's name, or on the heading when it is gone. */
function focusRow(name) {
  ($$('#rows [data-conn]').find(b => b.dataset.conn === name) || $('#connections-title')).focus();
}

function testStatus(c) {
  const t = tested.get(c.name);
  if (!t) return el('div', {}, el('span', { class: 'state', text: 'Not checked' }), c.tunnel ? el('small', { text: 'Starts its tunnel' }) : null);
  if (t.running) return el('div', {}, el('span', { class: 'state', text: 'Checking…' }));
  return el('div', {}, el('span', { class: 'state ' + t.kind, text: { ok: 'Connected', warn: 'Connected', err: 'Failed' }[t.kind] }),
    el('small', { class: t.kind === 'err' ? 'err-t' : null, text: t.short, title: t.detail }));
}

const address = c => c.tunnel || (c.host || '') + ':' + (c.port || defaultPort(typeOf(c)));

function row(c) {
  const menu = el('wa-dropdown', { placement: 'bottom-end' },
    el('wa-button', { slot: 'trigger', appearance: 'plain', size: 's' }, el('wa-icon', { name: 'ellipsis-vertical', label: 'Actions for ' + c.name })),
    el('wa-dropdown-item', { value: 'test' }, 'Test'), el('wa-dropdown-item', { value: 'edit' }, 'Edit'),
    el('wa-dropdown-item', { value: 'delete', variant: 'danger' }, 'Delete'));
  menu.addEventListener('wa-select', ev => {
    const action = ev.detail.item.value;
    if (action === 'test') testSaved(c);
    else if (action === 'edit') openWizard(c);
    else deleteConnection(c);
  });
  const held = state.unconfirmed && state.unconfirmed.changes.some(x => x.startsWith(c.name + ':'));
  const schemas = (c.schemas || []).length ? some(c.schemas, 4) : typeOf(c) === 'postgres' ? 'All schemas in ' + c.database : 'All databases';
  const writes = accessOf(c) !== 'read-only';
  const spoken = [c.name, accessWords(c), held ? 'changes on hold, not in effect' : null, writes ? (asksFirst(c) ? 'asks you before each change' : 'runs changes without asking') : null].filter(Boolean).join(', ');
  const li = el('li', { class: 'row' },
    el('div', {}, el('strong', {}, el('button', { type: 'button', 'data-conn': c.name, 'aria-label': spoken + '. Edit', text: c.name })), c.description ? el('small', { text: c.description }) : null),
    el('div', {}, el('span', { class: 'mono l1', text: address(c), title: address(c) }), el('small', { text: schemas })),
    el('div', {}, el('span', { class: 'acc l1' }, ladder(accessOf(c), asksFirst(c)), writes ? askChip(asksFirst(c)) : null),
      protectionWords(c) ? el('small', { text: protectionWords(c) }) : null,
      held ? el('small', { class: 'warn-t loud', text: 'On hold, not in effect yet' }) : null),
    testStatus(c), menu);
  li.addEventListener('click', ev => { if (!ev.target.closest('wa-dropdown')) openWizard(c); });
  return li;
}

/** The result in a few words for the list; the whole advice shows on the connection's own page. */
function shortResult(r, c) {
  const v = r.product + ' ' + String(r.version).split(' ')[0];
  if (r.refused) return 'Refused: account can write';
  if (accessOf(c) === 'read-only' && r.writePrivileges.length) return 'Account can write';
  return r.riskyPrivileges.length ? 'More rights than needed' : v;
}

const advice = r => String(r.advice || '').replace(/^Connected\. /, '');

async function runTest(c) {
  try {
    const r = await api('POST', '/api/test', { connection: connectionFromSaved(c), secret: { mode: 'keep' }, original: c.name });
    return r.ok ? { kind: grantKind(r, c), title: 'Connected to ' + r.product + ' ' + r.version, short: shortResult(r, c), detail: advice(r), schemas: r.schemas }
      : { kind: 'err', title: 'Could not connect', short: r.error, detail: r.error, tunnelOutput: r.tunnelOutput };
  } catch (e) {
    if (e instanceof SignedOut) throw e;
    return { kind: 'err', title: 'Could not test', short: e.message, detail: e.message };
  }
}

async function testSaved(c) {
  tested.set(c.name, { running: true });
  renderRows();
  try { tested.set(c.name, await runTest(c)); } catch { return; }
  if (state.connections.some(x => x.name === c.name)) renderRows();
  const t = tested.get(c.name);
  if (view === 'edit' && wiz.existing && wiz.existing.name === c.name && !wiz.proposal && t.schemas && !wiz.schemas.length) { fillSchemas(t.schemas); updateForm(); }
}

/** Checks each saved connection once when the page opens, except those whose test would start a tunnel. */
function testAll() {
  if (state.unconfirmed) return;
  for (const c of state.connections) if (!c.tunnel && !tested.has(c.name)) testSaved(c);
}

async function deleteConnection(c) {
  const extra = c.password.managed ? ' Its saved password is removed too.' : '';
  if (!(await ask('Delete ' + c.name + '?', 'The agent can no longer use this connection.' + extra, 'Delete'))) return;
  try {
    const r = await api('DELETE', '/api/connections/' + encodeURIComponent(c.name));
    tested.delete(c.name);
    if (view === 'edit') { closeWizard(); showView('connections'); }
    savedMessage('Deleted ' + c.name + '.', r);
    await refresh();
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  }
}

// ------------------------------------------------------------------ changes on hold (proposals, edits outside)

/** One held change: the setting, its values, and what it means. A list shows what was added and removed. */
function heldChange(label, from, to, flag, meaning, isNew) {
  const loud = flag === 'command' ? 'v cmd' : flag ? 'v more' : 'v new';
  const vals = [];
  if (Array.isArray(from) || Array.isArray(to)) {
    const a = from || [], b = to || [];
    if (!a.length && !isNew) vals.push(el('span', { class: 'v gone', text: 'all' }));
    for (const x of b.filter(v => !a.includes(v))) vals.push(el('span', { class: loud, text: '+ ' + x }));
    for (const x of a.filter(v => !b.includes(v))) vals.push(el('span', { class: 'v gone', text: x }));
    for (const x of a.filter(v => b.includes(v))) vals.push(el('span', { class: 'v', text: x }));
    if (!b.length) vals.push(el('span', { class: loud, text: label.startsWith('Databases') ? 'all' : 'none' }));
  } else {
    const words = { 'read-only': 'Reads only', 'read-write': 'Reads and writes', ddl: 'Reads, writes, schema', true: 'on', false: 'off' };
    if (label === FIELD_LABELS.confirmChanges) Object.assign(words, { true: 'Asks you first', false: 'Runs without asking' });
    const show = v => (v === null || v === undefined || v === '' ? 'none' : words[v] || String(v));
    if (!isNew) vals.push(el('span', { class: 'v gone' + (words[from] ? ' words' : ''), text: show(from) }), '→');
    vals.push(el('span', { class: loud + (words[to] ? ' words' : ''), text: show(to) }));
  }
  return el('div', { class: 'chg' }, el('b', { text: label }), el('span', { class: 'vals' }, vals),
    meaning ? el('p', { class: flag === 'command' ? 'err-t' : 'warn-t', text: meaning }) : null);
}

function renderEdited() {
  const u = state.unconfirmed;
  const rows = u.changes.map(text => {
    const m = /^([^:]+): (.*)$/.exec(text);
    const [conn, rest] = m ? [m[1], m[2]] : ['', text];
    const added = rest === 'new connection' && state.connections.find(c => c.name === conn);
    if (added) return heldConnection(added);
    const arrow = /^(.*?)\s+(\S+) -> (\S+)$/.exec(rest);
    if (arrow) return heldChange(conn, arrow[2], arrow[3], 'escalation', arrow[1] === 'access' ? ESCALATION_NOTES.access : arrow[1]);
    return el('div', { class: 'chg' }, el('b', { text: conn }), el('span', { class: 'warn-t', text: rest.charAt(0).toUpperCase() + rest.slice(1) }));
  });
  // Each connection's commands go under its last change.
  $('#edited-list').replaceChildren(...rows.flatMap((row, i) => {
    const conn = u.changes[i].split(':')[0];
    const more = u.changes.slice(i + 1).some(text => text.startsWith(conn + ':'));
    return [row, ...(more ? [] : u.commands[conn] || []).map(command =>
      heldChange('', null, command, 'command', 'Runs on your computer if you keep it. Read it first.', true))];
  }));
}

/** A connection added outside the page: where it goes and what the agent could do with it. */
function heldConnection(c) {
  const writes = accessOf(c) !== 'read-only';
  return el('div', { class: 'chg' }, el('b', { text: c.name }), el('span', { class: 'vals' },
    el('span', { class: 'words', text: 'New connection' }), c.tunnel ? null : el('span', { class: 'v new', text: address(c) }),
    el('span', { class: (writes ? 'v more' : 'v new') + ' words', text: accessWords(c) }), writes ? askChip(asksFirst(c)) : null));
}

/** Whether an edit made here gives the agent more. Only for the colour of the row: the server decides what needs the tick. */
function widens(k, from, to) {
  const rank = v => ['read-only', 'read-write', 'ddl'].indexOf(v || 'read-only');
  const a = Array.isArray(from) ? from : [], b = Array.isArray(to) ? to : [];
  if (k === 'access') return rank(to) > rank(from);
  if (k === 'schemas') return a.length > 0 && (!b.length || b.some(x => !a.includes(x)));
  if (k === 'maskColumns' || k === 'denyTableData') return a.some(x => !b.includes(x));
  if (k === 'confirmChanges') return from !== false && to === false;
  if (k === 'requireReadOnlyGrants') return !!from && !to;
  return (k === 'allowDrop' || k === 'allowCall') && !from && !!to;
}

function reviewProposal(p) {
  const saved = p.edit ? state.connections.find(c => c.name === p.name) : null;
  openWizard(saved, p);
}

/** What the proposal changes, risky changes first, then what the user has edited on top. */
function renderHeld(edits) {
  const p = wiz.proposal;
  const notes = { address: 'A different server or account, so you type the password again.', command: COMMAND_NOTE };
  const sorted = p.changes.slice().sort((a, b) => Number(!!b.flag) - Number(!!a.flag));
  const now = connectionFromForm();
  const plain = (k, v) => (k === 'limits' ? Object.entries(v || {}).map(([n, x]) => n + ' ' + x).join(', ') : v);
  // Always what Save would store: an edited row shows the edited value, not the proposed one.
  const mine = edits.map(k => {
    const ch = p.changes.find(x => x.field === k);
    const from = ch ? ch.from : p.edit ? (wiz.existing || {})[k] ?? wiz.start.c[k] : wiz.start.c[k];
    const wider = widens(k, from, now[k]) || (!p.edit && widens(k, wiz.start.c[k], now[k]));
    const row = heldChange(FIELD_LABELS[k] || CHANGE_NAMES[k], plain(k, from), plain(k, now[k]), wider ? 'escalation' : null,
      wider ? ESCALATION_NOTES[k] || 'Gives the agent more than before.' : null, !p.edit && !!ch);
    row.firstChild.append(el('small', { text: 'edited by you' }));
    return editable(row, k);
  });
  $('#proposal-changes').replaceChildren(...mine, ...sorted.filter(ch => !edits.includes(ch.field)).map(ch => editable(heldChange(FIELD_LABELS[ch.field] || ch.field, ch.from, ch.to, ch.flag,
    ch.flag === 'escalation' ? ESCALATION_NOTES[ch.field] || 'Gives the agent more than before.' : notes[ch.flag], !p.edit), ch.field)));
  const left = p.changes.filter(ch => ch.flag && !edits.includes(ch.field));
  $('#proposal-confirm').textContent = edits.length && !$('#proposal-changes .more, #proposal-changes .cmd') ? 'Save with my edits' : tickWords(left, edits);
}

/** Adds the button that opens the form at a proposed setting. */
function editable(row, k) {
  row.append(el('button', { type: 'button', class: 'link chg-edit', 'aria-label': 'Edit ' + (FIELD_LABELS[k] || k), onclick: () => editField(k) }, 'Edit'));
  return row;
}

function editField(k) {
  const field = F({ schemas: 'scope', limits: 'limit_maxRows' }[k] || k);
  openAt(field.matches('fieldset') ? $('input:checked', field) : field);
}

/** The tick says what is accepted, not that something was checked. */
function tickWords(risky, edits) {
  if (risky.length !== 1 || edits.length) return 'I accept every highlighted change' + (edits.length ? ', and my edits' : '');
  const [ch] = risky;
  if (ch.field === 'schemas') {
    const added = (ch.to || []).filter(x => !(ch.from || []).includes(x));
    return added.length ? 'Let the agent reach ' + some(added, 3) : 'Let the agent reach every database';
  }
  return ch.flag === 'command' ? 'I read the tunnel command' : ch.field === 'access' ? 'Let the agent change more' : 'I accept the highlighted change';
}

function renderProposal(p) {
  $('#proposal-box').hidden = !p;
  $('#reject-btn').hidden = !p;
  $('#edit-cancel').textContent = p ? 'Decide later' : 'Cancel';
  $('#proposal-confirm').hidden = !(p && p.needsConfirmation);
  $('#proposal-confirm').checked = false;
  $('#form').hidden = !!p;
  $('#proposal-details').hidden = false;
  if (!p) return;
  $('#proposal-reason').textContent = p.reason;
  const long = p.reason.length > 360 || p.reason.split('\n').length > 4;
  $('#proposal-reason').classList.toggle('short', long);
  $('#reason-all').hidden = !long;
  renderHeld([]);
  $('#proposal-login').hidden = p.edit && !p.addressChanged;
}

/** There is one password field: next to the proposal when that needs a password, otherwise in the form. */
function placePassword() {
  const asked = !!wiz.proposal && !$('#proposal-login').hidden;
  const holder = asked ? $('#password-row-proposal') : $('#password-row-form');
  if (F('password').parentElement !== holder) holder.append(F('password'));
  F('password').hint = asked ? 'Only you type this. The agent never sees it.' : '';
}

// ------------------------------------------------------------------ one connection

const F = name => $('#f-' + name);
const fval = name => String(F(name).value ?? '');
const reachTunnel = () => F('reach').value === 'tunnel';
const tags = name => (F(name).value || []).map(s => String(s).trim()).filter(Boolean);
const keepChoice = () => $('#f-storage [data-keep]');

/** Lets a group of native radio buttons be read and set like the other fields. */
function radioField(group) {
  Object.defineProperty(group, 'value', {
    get: () => ($('input:checked', group) || {}).value,
    set: v => { for (const i of $$('input', group)) i.checked = i.value === v; },
  });
}

/** What the form says about the database follows its type: the default port, and what "database" means. */
function updateTypeRows() {
  const type = F('type').value;
  const previous = F('type').dataset.shown;
  if (previous && previous !== type && Number(fval('port') || 0) === defaultPort(previous)) F('port').value = String(defaultPort(type));
  F('type').dataset.shown = type;
  const pg = type === 'postgres';
  // PostgreSQL connects to one database, so Test needs it: the field moves up to the address.
  const holder = pg ? $('#database-row-connect') : $('#database-row-databases');
  if (F('database').parentElement !== holder) holder.append(F('database'));
  $('#database-row-connect').hidden = !pg;
  F('database').required = pg;
  F('database').label = pg ? 'Database' : 'Default database';
  F('database').hint = pg ? '' : 'For table names written without one. Can be empty.';
  F('allowPublicKeyRetrieval').hidden = pg;
  $('#databases-title').textContent = pg ? 'Schemas' : 'Databases';
}

function openWizard(existing, proposal) {
  closeWizard();
  wiz.original = existing ? existing.name : null;
  wiz.existing = existing || null;
  wiz.tested = null;
  wiz.proposal = proposal || null;
  wiz.schemas = [];
  renderProposal(wiz.proposal);
  placePassword();
  $('#edit-title').textContent = proposal ? (proposal.edit ? 'Change ' + proposal.name + '?' : 'Add ' + proposal.name + '?') : existing ? existing.name : 'Add connection';
  $('#edit-sub').textContent = proposal ? (proposal.edit ? 'Your agent proposes this. ' : 'Your agent proposes this connection. ') + 'It is not saved yet.' : existing ? existing.description || '' : 'Read only unless you choose otherwise.';
  $('#delete-row').hidden = !existing || !!proposal;
  $('#test-result').replaceChildren();
  $('#schema-checks').replaceChildren();
  $('#schema-pick').hidden = true;

  const c = proposal ? proposal.connection : existing || {};
  F('name').value = c.name || '';
  F('description').value = c.description || '';
  F('host').value = c.host || '';
  F('type').value = typeOf(c);
  delete F('type').dataset.shown;
  F('port').value = String(c.port || defaultPort(typeOf(c)));
  F('reach').value = c.tunnel ? 'tunnel' : 'direct';
  F('tunnel').value = c.tunnel || '';
  updateTunnelRows();
  F('sslMode').value = (c.sslMode || 'PREFERRED').toUpperCase();
  F('allowPublicKeyRetrieval').checked = !!c.allowPublicKeyRetrieval;
  F('user').value = c.user || '';
  F('password').value = '';
  F('database').value = c.database || '';
  F('schemasExtra').value = (c.schemas || []).slice();
  F('scope').value = (c.schemas || []).length ? 'some' : 'all';
  F('access').value = c.access || 'read-only';
  F('requireReadOnlyGrants').checked = !!c.requireReadOnlyGrants;
  F('allowDrop').checked = !!c.allowDrop;
  F('allowCall').checked = !!c.allowCall;
  F('confirmChanges').checked = c.confirmChanges !== false;
  F('denyTableData').value = (c.denyTableData || []).slice();
  F('maskColumns').value = (c.maskColumns || []).slice();
  F('privacyReviewed').checked = !!c.privacyReviewed;
  updateTypeRows();
  for (const k of LIMITS) {
    F('limit_' + k).value = (c.limits || {})[k] !== undefined ? String(c.limits[k]) : '';
    F('limit_' + k).placeholder = String(state.defaults[k]);
  }
  setupStorage(existing);
  $('#connect-more').open = F('storage').value !== 'file' && F('storage').value !== 'keep';
  updateAccessRows();
  for (const s of $$('.sec')) s.open = existing ? s.dataset.sec === 'access' : ['connection', 'access'].includes(s.dataset.sec);

  const t = existing && !proposal && tested.get(existing.name);
  if (t && !t.running) {
    if (t.kind !== 'ok') showResult({ ...t, detail: t.short }); // Test shows it in full.
    if (t.schemas) fillSchemas(t.schemas);
  }
  schemaHint();
  wiz.start = snapshot();
  updateForm();
  showView('edit');
  if (existing || proposal) $('#edit-title').focus(); else setTimeout(() => F('name').focus(), 60);
}

const LIMITS = ['maxRows', 'queryTimeoutSeconds', 'maxAffectedRows'];
/** Whether changes made outside this page wait for a decision: the server refuses to save until then. */
const onHold = () => !!state.unconfirmed;
const nonePicked = () => F('scope').value === 'some' && !selectedSchemas().length;
/** Whether Save keeps a typed password: one from a command, a variable or the user's own file is never overwritten. */
const storesPassword = () => F('storage').value === 'file';
const snapshot = () => ({ c: connectionFromForm(), s: JSON.stringify([F('storage').value, storesPassword() ? fval('password') : '', fval('envName')]) });

const CHANGE_NAMES = { name: 'name', description: 'description', host: 'host', port: 'port', type: 'database type', tunnel: 'tunnel command', user: 'user',
  database: 'default database', schemas: 'databases', access: 'access', requireReadOnlyGrants: 'account check', allowDrop: 'DROP and TRUNCATE', allowCall: 'stored procedures',
  confirmChanges: 'asking first', denyTableData: 'blocked tables', maskColumns: 'masked columns', privacyReviewed: 'privacy review', limits: 'limits',
  sslMode: 'encryption', allowPublicKeyRetrieval: 'public key retrieval' };

/** The settings that differ from what the form opened with. */
function changedKeys() {
  if (!wiz.start) return [];
  const now = snapshot();
  const out = Object.keys(CHANGE_NAMES).filter(k => JSON.stringify(now.c[k]) !== JSON.stringify(wiz.start.c[k]));
  return now.s !== wiz.start.s ? [...out, 'password'] : out;
}

const formChanges = () => changedKeys().map(k => (k === 'access' ? accessWords(wiz.start.c) + ' → ' + accessWords(connectionFromForm()) : CHANGE_NAMES[k] || k));

/** Sets text only when it differs: replacing a button's label between press and release loses the click. */
function setText(node, text) {
  if (node.textContent !== text) node.textContent = text;
}

/** Keeps each section's one-line summary, the marks on the access cards and the bar in step with the form. */
function updateForm() {
  if (!wiz.start) return;
  const c = connectionFromForm();
  const where = c.tunnel || (c.host ? c.host + ':' + c.port : '');
  $('#sum-connection').textContent = where ? where + (c.user ? ' as ' + c.user : '') : '';
  $('#sum-access').replaceChildren(accessWords(c), ...(c.access === 'read-only' ? [] : [askChip(c.confirmChanges)]));
  const asks = c.confirmChanges;
  $('#confirm-row').classList.toggle('off', !asks);
  setText($('#confirm-text'), asks ? 'Your agent waits. You see what a change would do first, and nothing runs until you say yes.' : 'Off: your agent’s changes run at once, and you won’t see them first.');
  $('#sum-connection').classList.toggle('mono', !!c.tunnel);
  $('#sum-databases').textContent = nonePicked() ? 'None picked yet' : c.schemas.length ? c.schemas.join(', ') : 'All the account can see';
  $('#schemas-row').hidden = F('scope').value === 'all';
  for (const [n, eg] of [['maskColumns', 'e.g. email, *_iban'], ['denyTableData', 'e.g. *.payment_methods']]) F(n).placeholder = tags(n).length ? '' : eg;
  $('#sum-privacy').textContent = protectionWords(c) || 'Nothing masked or blocked';
  const l = c.limits || {};
  $('#sum-limits').textContent = [l.maxRows && count(l.maxRows, 'row') + ' per query', l.queryTimeoutSeconds && 'stops queries after ' + l.queryTimeoutSeconds + ' s',
    l.maxAffectedRows && count(l.maxAffectedRows, 'row') + ' per change'].filter(Boolean).join(', ') || 'Same as in Settings';
  for (const s of $$('[data-ladder]')) s.replaceChildren(...ladder(s.dataset.ladder, c.confirmChanges).childNodes);
  const changed = formChanges();
  const p = wiz.proposal;
  if (p) {
    const edits = changedKeys().filter(k => k !== 'password');
    const key = JSON.stringify(edits.map(k => [k, c[k]]));
    if (key !== (wiz.edits || '[]')) {
      // The tick covered what was shown then, so another edit asks for it again.
      wiz.edits = key;
      $('#proposal-confirm').checked = false;
      renderHeld(edits);
    }
  }
  const wider = wiz.existing && !p ? changedKeys().filter(k => widens(k, wiz.start.c[k], c[k])).map(k => (k === 'access' ? accessWords(wiz.start.c) + ' → ' + accessWords(c) : CHANGE_NAMES[k] || k)) : [];
  const silent = c.access !== 'read-only' && !c.confirmChanges && (wiz.start.c.confirmChanges || wiz.start.c.access === 'read-only');
  const note = $('#password-hint');
  note.hidden = F('password').parentElement !== $('#password-row-form') || ('testOnly' in note.dataset && storesPassword());
  const testOnly = !storesPassword() && F('storage').value !== 'none' && fval('password') ? ' The typed password is only used by Test.' : '';
  const warning = silent ? 'Changes will run without asking you.' : !nonePicked() && wiz.start.c.schemas.length && !c.schemas.length ? 'The agent will reach every database the account can see.'
    : wider.length ? 'Gives the agent more: ' + wider.join(', ') + '.' : '';
  if (onHold()) status('Decide on the changes made outside this page first.', true);
  else if (!wiz.failed) {
    status(nonePicked() ? 'Pick at least one database.' : warning ? warning : p ? '' : !wiz.existing ? '' : changed.length ? 'Changed: ' + changed.join(', ') + '.' : testOnly ? 'Nothing to save.' : 'No changes yet.');
    if (testOnly) $('#edit-status').append(testOnly);
    $('#edit-status').className = warning && !nonePicked() ? 'warn-t' : '';
  }
  $('#save-btn').disabled = onHold() || (!!wiz.existing && !p && !changed.length);
  setText($('#save-btn'), wiz.saveAnyway ? 'Save anyway' : p ? (p.edit ? 'Save changes' : 'Test and save') : wiz.existing ? 'Save' : 'Test and save');
}

function status(text, isError) {
  $('#edit-status').textContent = text || '';
  $('#edit-status').className = isError ? 'err-t' : '';
  wiz.failed = !!isError;
}

function wizardError(message) { status(message, !!message); }

function showResult(t) {
  const body = el('div', { class: 'result ' + t.kind }, el('b', { text: t.title }), t.detail ? el('p', { text: t.detail }) : null);
  appendTunnelOutput(body, t.tunnelOutput);
  $('#test-result').replaceChildren(body);
}

function fillSchemas(schemas) {
  const current = new Set(selectedSchemas());
  wiz.schemas = schemas.slice();
  $('#schema-checks').replaceChildren(...schemas.map(s => el('wa-checkbox', { value: s, checked: current.has(s), 'data-name': s.toLowerCase() }, s)));
  F('schemasExtra').value = tags('schemasExtra').filter(s => !schemas.includes(s));
  $('#schema-pick').hidden = schemas.length === 0;
  $('#schema-filter').hidden = schemas.length < 11;
  schemaHint();
}

function schemaHint() {
  const listed = !$('#schema-pick').hidden;
  const word = F('type').value === 'postgres' ? 'schemas' : 'databases';
  F('schemasExtra').label = listed ? 'Others, by name' : 'Names';
  $('#schemas-hint').textContent = listed ? '' : 'After a test you can pick ' + word + ' from a list.';
  $('#scope-title').textContent = 'The agent may use';
}

/** Shows a field of the form, opening what hides it, and moves to it. */
function openAt(input) {
  if (input.closest('#proposal-box')) { input.focus(); return; }
  for (let d = input.closest('details'); d; d = d.parentElement.closest('details')) d.open = true;
  $('#form').hidden = false;
  $('#proposal-details').hidden = true;
  input.focus();
}

function validate() {
  // A tag typed but not yet entered is added when its field loses focus.
  if (document.activeElement && document.activeElement.blur) document.activeElement.blur();
  for (const input of $$('#form wa-input, #form wa-select, #form wa-tag-input')) {
    if (input.disabled || input.hidden || input.closest('#form [hidden]')) continue;
    if (!input.checkValidity()) {
      wizardError((input.label || 'A field') + (String(input.value || '') ? ' is not valid.' : ' is missing.'));
      openAt(input);
      return false;
    }
  }
  const name = fval('name').trim();
  const fail = (message, input) => { wizardError(message); openAt(input); return false; };
  if (!NAME_RE.test(name)) return fail('Use letters, digits, - and _ for the name.', F('name'));
  if (name !== wiz.original && state.connections.some(c => c.name === name)) return fail('There is already a connection named ' + name + '.', F('name'));
  if (reachTunnel() && !fval('tunnel').includes('{port}')) return fail('Write {port} in the tunnel command where the local port goes.', F('tunnel'));
  if (nonePicked()) return fail('Pick at least one database, or let the agent use all of them.', $('#schema-pick').hidden ? F('schemasExtra') : $('#schema-checks wa-checkbox'));
  refreshPasswordStep();
  const s = secretFromForm();
  const p = wiz.existing ? wiz.existing.password : null;
  const canMove = p && ['plain', 'file'].includes(p.kind) && !addressChanged();
  if (s.mode === 'file' && !s.password && !canMove) {
    const message = addressChanged() ? 'The server or user changed: type the password again.' : 'Type the password, or choose “No password” under Password storage.';
    return fail(message, F('password'));
  }
  if (s.mode === 'env' && !/^[A-Za-z_][A-Za-z0-9_]*$/.test(s.envName)) return fail('Write the name of the environment variable, for example MYSQL_PASSWORD.', F('envName'));
  wizardError('');
  return true;
}

function confirmFirst() {
  const box = $('#proposal-confirm');
  if (!wiz.proposal || !wiz.proposal.needsConfirmation || box.checked) return true;
  wizardError('Tick “' + box.textContent + '” first.');
  box.focus();
  return false;
}

/** Tests what the form holds. Resolves true when it connected. */
async function testConnection() {
  if (!validate()) return false;
  const c = connectionFromForm();
  if (proposedCommandUnconfirmed(c) && !confirmFirst()) return false;
  const body = { connection: c, secret: secretFromForm(), original: wiz.original };
  if (wiz.proposal) body.confirmEscalation = $('#proposal-confirm').checked;
  $('#test-btn').loading = true;
  try {
    const r = await api('POST', '/api/test', body);
    if (!r.ok) {
      showResult({ kind: 'err', title: 'Could not connect', detail: r.error, tunnelOutput: r.tunnelOutput });
      return false;
    }
    const t = { kind: grantKind(r, c), title: 'Connected to ' + r.product + ' ' + r.version, short: shortResult(r, c), detail: advice(r), schemas: r.schemas };
    showResult(t);
    wiz.tested = t;
    fillSchemas(r.schemas);
    return !r.refused;
  } catch (e) {
    if (!(e instanceof SignedOut)) showResult({ kind: 'err', title: 'Could not test', detail: e.message });
    return false;
  } finally {
    $('#test-btn').loading = false;
    updateForm();
  }
}

async function saveWizard() {
  const btn = $('#save-btn');
  if (!confirmFirst() || !validate()) return;
  btn.loading = true;
  try {
    // A new connection is tested first; a second press saves it anyway, for a server that is off right now.
    if (!wiz.existing && !wiz.saveAnyway && !(await testConnection())) {
      if (!wiz.failed) {
        wizardError('It did not connect, so it is not saved yet.');
        wiz.saveAnyway = true;
        setText(btn, 'Save anyway');
      }
      return;
    }
    const c = connectionFromForm();
    const body = { connection: c, secret: secretFromForm(), original: wiz.original };
    if (wiz.proposal) {
      body.proposal = wiz.proposal.id;
      body.confirmEscalation = $('#proposal-confirm').checked;
    }
    const answered = wiz.proposal && wiz.proposal.id === openedFor;
    const unreached = wiz.saveAnyway;
    const r = await api('PUT', '/api/connections/' + encodeURIComponent(c.name), body);
    if (wiz.original) tested.delete(wiz.original);
    if (wiz.tested) tested.set(c.name, wiz.tested);
    closeWizard();
    showView('connections');
    savedMessage('Saved ' + c.name + '.', r, unreached ? ' It could not connect yet.' : null);
    await refresh();
    focusRow(c.name);
    testAll();
    if (answered && !Object.keys((r && r.problems) || {}).length) closeSoon();
  } catch (e) {
    if (!(e instanceof SignedOut)) wizardError(e.message);
  } finally {
    btn.loading = false;
  }
}

function closeWizard() {
  F('password').value = '';
  wiz.start = null;
  wiz.proposal = null;
  wiz.saveAnyway = false;
  wiz.failed = false;
  wiz.edits = '';
}

async function rejectProposal() {
  if (!wiz.proposal) return;
  let answered = false;
  try {
    await api('POST', '/api/proposals/' + encodeURIComponent(wiz.proposal.id) + '/reject', {});
    toast('Rejected. The agent has been told.');
    answered = wiz.proposal.id === openedFor;
  } catch (e) {
    if (e instanceof SignedOut) return;
    toast(e.message, 'err');
  }
  closeWizard();
  showView('connections');
  await refresh().catch(() => {});
  $('#connections-title').focus();
  if (answered) closeSoon();
}

function connectionFromSaved(c) {
  return {
    name: c.name, description: c.description, host: c.host, port: c.port, tunnel: c.tunnel, database: c.database, user: c.user,
    access: c.access, allowDrop: c.allowDrop, allowCall: c.allowCall, confirmChanges: c.confirmChanges, sslMode: c.sslMode,
    allowPublicKeyRetrieval: c.allowPublicKeyRetrieval, requireReadOnlyGrants: c.requireReadOnlyGrants,
    schemas: c.schemas, denyTableData: c.denyTableData, maskColumns: c.maskColumns,
    privacyReviewed: c.privacyReviewed, limits: c.limits,
    poolSize: c.poolSize, connectTimeoutSeconds: c.connectTimeoutSeconds,
  };
}

/** Whether host, port or user differ from the saved connection: then its password is not reused. */
function addressChanged() {
  const e = wiz.existing;
  return !!e && addressDiffers(e, {
    type: F('type').value, tunnel: reachTunnel() ? fval('tunnel') : '', host: fval('host'), port: fval('port'), user: fval('user'),
  });
}

/** When the address changed, the saved password must be typed again. */
function refreshPasswordStep() {
  if (!addressChanged()) {
    if (wiz.addressNote) setupStorage(wiz.existing);
    wiz.addressNote = false;
    return;
  }
  wiz.addressNote = true;
  if (!keepChoice().hidden && F('storage').value === 'keep') F('storage').value = 'file';
  keepChoice().hidden = true;
  if (wiz.proposal && F('storage').value === 'env') F('storage').value = 'file';
  delete $('#password-hint').dataset.testOnly;
  $('#password-hint').textContent = 'The server or user changed, so the saved password is not used for it. Enter the password.';
  updateStorageRows();
}

function setupStorage(existing) {
  const p = existing ? existing.password : null;
  keepChoice().hidden = true;
  let mode = 'file';
  let hint = '';
  F('envName').value = '';
  if (p) {
    if (p.kind === 'none') {
      mode = 'none';
    } else if (p.kind === 'file' && p.managed) {
      mode = 'file';
      hint = 'Saved. Leave empty to keep it.';
    } else if (p.kind === 'env') {
      mode = 'env';
      F('envName').value = p.name;
      hint = 'Only used by Test; the server reads ' + p.name + '.';
    } else {
      mode = 'keep';
      keepChoice().hidden = false;
      $('#keep-detail').textContent = 'Currently: ' + passwordText(p) + '.';
      hint = p.kind === 'plain'
        ? 'Choose “On this computer” under Password storage to move it out of config.yaml; no need to type it again.'
        : 'Only used by Test. To save a typed password, choose “On this computer” under Password storage.';
    }
  }
  F('storage').value = mode;
  $('#password-hint').textContent = hint;
  $('#password-hint').toggleAttribute('data-test-only', hint.startsWith('Only used by Test'));
  updateStorageRows();
}

function updateStorageRows() {
  const mode = F('storage').value;
  F('envName').hidden = mode !== 'env';
  F('password').disabled = mode === 'none';
  setText($('#p-none'), mode === 'none' ? 'This account has a password' : 'This account has no password');
}

function updateAccessRows() {
  const access = F('access').value;
  $('#require-row').hidden = access !== 'read-only';
  $('#drop-row').hidden = access !== 'ddl';
  $('#call-row').hidden = access === 'read-only';
  $('#confirm-row').hidden = access === 'read-only';
  if (access !== 'read-only') F('requireReadOnlyGrants').checked = false;
  if (access !== 'ddl') F('allowDrop').checked = false;
  if (access === 'read-only') F('allowCall').checked = false;
}

function updateTunnelRows() {
  const on = reachTunnel();
  $('#direct-row').hidden = on;
  $('#tunnel-row').hidden = !on;
}

/** Whether the form would run a tunnel command the agent proposed before the user ticked the box. */
function proposedCommandUnconfirmed(c) {
  const p = wiz.proposal;
  if (!p || !c.tunnel || !p.needsConfirmation || $('#proposal-confirm').checked) return false;
  const saved = wiz.existing ? String(wiz.existing.tunnel || '') : '';
  return c.tunnel === String(p.connection.tunnel || '') && c.tunnel !== saved;
}

/** The tunnel command's last lines, under a failed test. */
function appendTunnelOutput(node, lines) {
  if (!lines || !lines.length) return;
  node.append(el('small', { text: 'Tunnel output:' }), el('pre', { class: 'tunnel-output', text: lines.join('\n') }));
}

function connectionFromForm() {
  const base = wiz.existing ? connectionFromSaved(wiz.existing) : {};
  const limits = Object.assign({}, base.limits || {});
  for (const k of ['maxRows', 'queryTimeoutSeconds', 'maxAffectedRows']) {
    const v = fval('limit_' + k).trim();
    if (v) limits[k] = Number(v); else delete limits[k];
  }
  const tunnel = reachTunnel();
  return Object.assign(base, {
    name: fval('name').trim(),
    description: fval('description').trim(),
    host: tunnel ? '' : fval('host').trim(),
    type: F('type').value,
    port: tunnel ? null : fval('port') ? Number(fval('port')) : defaultPort(F('type').value),
    tunnel: tunnel ? fval('tunnel').trim() : '',
    sslMode: fval('sslMode'),
    allowPublicKeyRetrieval: F('allowPublicKeyRetrieval').checked,
    user: fval('user'),
    database: fval('database').trim(),
    schemas: F('scope').value === 'all' ? [] : selectedSchemas(),
    access: F('access').value,
    requireReadOnlyGrants: F('requireReadOnlyGrants').checked,
    allowDrop: F('allowDrop').checked,
    allowCall: F('allowCall').checked,
    confirmChanges: F('confirmChanges').checked,
    denyTableData: tags('denyTableData'),
    maskColumns: tags('maskColumns'),
    privacyReviewed: F('privacyReviewed').checked,
    limits,
  });
}

function secretFromForm() {
  const mode = F('storage').value;
  return { mode, password: mode === 'none' ? '' : fval('password'), envName: fval('envName').trim() };
}

function selectedSchemas() {
  const picked = $$('#schema-checks wa-checkbox').filter(c => c.checked).map(c => c.value);
  return schemaList(F('type').value, fval('database').trim(), [...picked, ...tags('schemasExtra')],
    (wiz.existing || (wiz.proposal && wiz.proposal.connection) || {}).schemas || []);
}

/** ok, warn (can write on a read-only connection, or risky privileges) or err (the server refuses it). */
function grantKind(r, c) {
  if (r.refused) return 'err';
  const writes = accessOf(c) === 'read-only' && r.writePrivileges.length > 0;
  return writes || r.riskyPrivileges.length > 0 ? 'warn' : 'ok';
}

/**
 * A window opened for one proposal is done once it is answered: close it like a dialog, after
 * the message has been read. Browsers only let a page close a window that opened on it directly;
 * elsewhere this does nothing and the page stays.
 */
function closeSoon() {
  openedFor = null;
  setTimeout(() => window.close(), 1800);
}

function same(a, b) {
  return a === b || (a !== null && b !== null && a !== undefined && b !== undefined && String(a) === String(b));
}

function value(v, cls) {
  if (v === null || v === undefined) return el('span', { class: 'null' + (cls ? ' ' + cls : ''), text: 'NULL' });
  // Date-times arrive as 2026-12-09T13:00:00; people read them with a space.
  const text = typeof v === 'string' ? v.replace(/^(\d{4}-\d\d-\d\d)T(\d\d:\d\d)/, '$1 $2') : String(v);
  return el('span', { class: cls || null, text });
}

async function pollChange() {
  if (!changeView.id) return;
  try {
    const d = await api('GET', '/api/changes/' + encodeURIComponent(changeView.id));
    if (d.status !== 'waiting') changeEnded(d.status);
    changeView.misses = 0;
  } catch (e) {
    // One failed poll says nothing about the request, so it is asked again before giving up.
    if (!(e instanceof SignedOut) && ++changeView.misses > 3) changeEnded('lost');
  }
}

function stopChangeTimers() {
  clearInterval(changeView.timer);
  clearInterval(changeView.poll);
  changeView.timer = changeView.poll = null;
}

/** Applies or undoes the edits made outside the page. */
async function answerEdits(action) {
  if (!state.unconfirmed) return;
  const buttons = [$('#edited-apply-btn'), $('#edited-undo-btn')];
  for (const b of buttons) b.disabled = true;
  try {
    const res = await api('POST', '/api/config/' + action, { id: state.unconfirmed.id });
    const problems = Object.entries(res.problems || {});
    if (action === 'confirm') {
      toast(problems.length ? 'Applied. ' + problems.map(([k, v]) => k + ': ' + v).join('; ')   : 'Kept. The agent can use these settings now.', problems.length ? 'err' : 'ok');
    } else {
      toast('Undone. config.yaml is back to what you last saved here.', 'ok');
    }
    $('#edited-dialog').open = false;
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  } finally {
    for (const b of buttons) b.disabled = false;
    await refresh();
    testAll();
    setTimeout(() => $('#connections-title').focus(), 300); // after the dialog has handed focus back
  }
}

async function editorAction(c, action, btn, extra) {
  if (action === 'add' && c.state === 'other'
      && !(await ask('Replace the other “safer-sql-mcp” server?', c.label + ' already has a server called “safer-sql-mcp”. It is replaced by this one.', 'Replace'))) return;
  btn.loading = true;
  try {
    state.client = await api('POST', '/api/editors/' + encodeURIComponent(c.id), Object.assign({ action }, extra));
    renderEditor();
    renderConnections();
    toast(action === 'add' ? 'Added to ' + c.label + '. Restart it, or reload its MCP servers.' : 'Removed from ' + c.label + '.');
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  } finally {
    btn.loading = false;
  }
}

// ------------------------------------------------------------------ the agent asks

const ENDED = {
  approved: ['wait', 'Running', ''],
  done: ['done', 'Done', ''],
  failed: ['no', 'It failed', ''],
  rejected: ['no', 'Not run', 'The agent was told not to run it.'],
  expired: ['no', 'Not run', 'Nobody answered in time. The agent was told.'],
  withdrawn: ['no', 'Not run', 'The agent stopped waiting for this.'],
  lost: ['no', 'Lost contact', 'This page can’t tell whether it ran. Ask your agent, or look at the data.'],
  gone: ['no', 'No longer waiting', 'This request was already answered or has ended.'],
  dismissed: ['no', 'Not run', 'The window was closed before anyone answered. The agent was told.'],
};

async function showChange(id) {
  stopChangeTimers();
  changeView.id = id;
  showView('change');
  try {
    renderChange(await api('GET', '/api/changes/' + encodeURIComponent(id)));
  } catch (e) {
    if (!(e instanceof SignedOut)) { changeView.words = null; $('#evidence').replaceChildren(); changeEnded(/no longer|not found|unknown/i.test(e.message) ? 'gone' : 'lost'); }
  }
}

const KEY_ONLY = 'foreign key changed'; // the row stays; only its reference changes
const plainName = t => String(t || '').split('.').pop();

/** The request in words: what happens, on what, what the button says, and whether it destroys something. */
function wording(d, past) {
  const p = d.preview, kind = p && p.kind, n = d.affectedRows, cascades = d.cascades || [];
  const type = String(d.statementType || '').toUpperCase();
  const table = some((d.tables || []).map(plainName), 2), full = (d.tables || []).join(', ');
  if (d.runSeconds > 0) {
    const t = d.runSeconds % 60 ? d.runSeconds + ' seconds' : count(d.runSeconds / 60, 'minute');
    return { what: 'Let a query run up to ' + t, tail: '?', state: String(d.warning || 'It was stopped.').replace('the connection\'s ', 'the ') + ' Nothing has changed.', effect: [],
      after: ['It only reads, but it keeps the database busy. It stops after ' + t + '.'], short: true, button: 'Run up to ' + (d.runSeconds % 60 ? d.runSeconds + ' s' : d.runSeconds / 60 + ' min') };
  }
  if (n < 0) {
    const irreversible = /cannot be undone/.test(d.warning || '');
    return { what: d.summary || 'Run ' + type + (table ? ' on table ' + table : ''), state: 'Not tried: schema changes have no trial run. Nothing has changed yet.', effect: [],
      after: [irreversible ? el('b', { text: d.warning }) : (d.warning ? d.warning + ' ' : '') + 'There is no undo.'],
      button: d.button || 'Run ' + type, danger: irreversible };
  }
  if (d.verb === 'call' || d.verb === 'replace' || d.verb === 'upsert') return countedOnly(d, table, n);
  const verb = { delete: 'Delete', insert: 'Add' }[d.verb] || 'Change';
  const danger = verb === 'Delete' || cascades.some(c => c.effect !== KEY_ONLY);
  // Through foreign keys, rows elsewhere go with it, or only lose or change their reference; some cannot be counted.
  const counted = cascades.filter(c => c.rows !== null), unknown = cascades.filter(c => c.rows === null);
  const alike = counted.filter(c => verb === (c.effect === KEY_ONLY ? 'Change' : 'Delete')), other = counted.filter(c => !alike.includes(c));
  const sum = list => list.reduce((x, c) => x + c.rows, 0);
  const names = list => some(list.map(c => plainName(c.table)), 2);
  const main = n + sum(alike), otherVerb = verb === 'Delete' ? 'change' : 'delete';
  const effect = [];
  if (alike.length) effect.push(el('b', { class: verb === 'Delete' ? null : 'calm', text: count(sum(alike), 'row') + ' in ' + names(alike) }), verb === 'Delete' ? (past ? ' went with ' : ' go with ') + (n === 1 ? 'the one' : 'the ' + n) + ' in ' + table + ', through foreign keys. ' : (past ? ' followed' : ' follow') + ' through foreign keys. ');
  if (other.length) effect.push(el('b', { class: otherVerb === 'change' ? 'calm' : null, text: count(sum(other), 'row') + ' in ' + names(other) }), otherVerb === 'change' ? (past ? ' stayed but lost their' : sum(other) === 1 ? ' stays but loses its' : ' stay but lose their') + ' link to ' + table + '. ' : (past ? ' were' : ' are') + ' deleted through foreign keys. ');
  if (unknown.length) {
    const gone = unknown.some(c => c.effect !== KEY_ONLY);
    effect.push(el('b', { text: past ? 'Rows in ' + names(unknown) + ' may also have been ' + (gone ? 'deleted' : 'changed') : 'It may also ' + (gone ? 'delete' : 'change') + ' rows in ' + names(unknown) }), ', which could not be counted.');
  }
  if (!cascades.length && d.warning) effect.push(el('b', { text: d.warning }));
  else if (!cascades.length) {
    const cols = verb === 'Change' && p && p.columns ? changedColumns(p) : [];
    const where = el('span', { class: 'mono', text: full });
    if (cols.length) effect.push(past ? 'Set ' : 'Sets ', el('b', { class: 'calm', text: some(cols, 3) }), ' in ', where);
    else effect.push(el('b', { class: danger ? null : 'calm', text: verb === 'Add' ? count(n, 'new row') : count(n, 'row') }), verb === 'Delete' ? ' from ' : ' in ', where);
  }
  const where = [table, ...alike.slice(0, 2).map(c => plainName(c.table))].join(' and ') + (alike.length > 2 ? ' and others' : '');
  const maybe = unknown.length ? ', and maybe more in ' + names(unknown) + ',' : '';
  const all = main + sum(other);
  return { what: verb + ' ' + count(main, 'row') + { Add: ' to ', Delete: ' from ', Change: ' in ' }[verb] + where
    + (other.length ? ' and ' + otherVerb + ' ' + sum(other).toLocaleString('en') + ' in ' + names(other) : '') + maybe, effect, danger, verb,
    state: 'Tried once and rolled back. Nothing has changed yet.',
    button: verb + ' ' + (other.length ? count(main, 'row') + ', ' + otherVerb + ' ' + sum(other).toLocaleString('en') : count(main, 'row')) + (unknown.length ? ' or more' : ''),
    after: ['There is no undo. ', unknown.length ? 'It runs only if the counted rows still add up to ' + all.toLocaleString('en') + '. Rows in ' + names(unknown) + ' are not checked.'
      : 'It runs only if it still ' + (other.length ? 'affects' : { Delete: 'deletes', Add: 'adds', Change: 'changes' }[verb]) + ' exactly ' + count(all, 'row') + '.'] };
}

/** A write whose count does not say how many rows it adds, changes or deletes: it is told as the database counts it. */
function countedOnly(d, table, n) {
  const call = d.verb === 'call', replace = d.verb === 'replace', cascades = d.cascades || [];
  const all = n + cascades.reduce((x, c) => x + (c.rows || 0), 0);
  const effect = call ? ['A procedure can do several things. The database reported ', el('b', { text: count(n, 'changed row') }), '.']
    : [replace ? 'It deletes the rows that are in its way, then adds its own. ' : 'It adds rows, and changes those that are there already. ',
      'The database counted ', el('b', { text: count(n, 'row') }), replace ? ', where a replaced row counts twice.' : ', where a changed row can count twice.'];
  if (cascades.length) effect.push(' ', el('b', { text: String(d.warning) }));
  return { what: call ? 'Call a stored procedure' : (replace ? 'Replace rows in ' : 'Add or change rows in ') + table, effect, danger: call || replace,
    state: 'Tried once and rolled back. Nothing has changed yet.', button: call ? 'Call it' : replace ? 'Replace the rows' : 'Add or change',
    after: ['There is no undo. ', call ? 'It may do more than it did in the trial run if the data has changed.' : 'It runs only if the count is still ' + all.toLocaleString('en') + '.'] };
}

function changedColumns(p) {
  const keys = new Set(p.keyColumns || []);
  return p.columns.filter((c, i) => !keys.has(c) && p.rows.some(r => r.before && r.after && !same(r.before[i], r.after[i])));
}

/** One row of the sheet: the question on the left, its answer on the right. Every kind of request has the same rows in the same order. */
const line = (title, side, ...body) => el('section', { class: 'line' }, el('header', {}, el('h2', { text: title }), side || null), el('div', { class: 'ans' }, ...body));

/** Rows per table as bars: what is changed, or what a slow query reads. */
function meter(items) {
  const max = Math.max(1, ...items.map(i => i.rows || 0));
  return el('ul', { class: 'meter' }, items.map(i => {
    const fill = el('i');
    fill.hidden = items.some(x => x.rows === null); // no proportions when one of them is unknown
    if (i.calm) fill.className = 'calm';
    fill.style.width = Math.max(.5, 100 * i.rows / max) + '%'; // CSSOM: the CSP forbids style attributes
    return el('li', {}, el('span', {}, el('span', { class: 'mono', text: i.name }), i.note ? el('small', { text: i.note }) : null),
      el('span', { class: 'n', text: i.rows === null ? 'not counted' : i.about ? '~' + i.rows.toLocaleString('en') : i.rows.toLocaleString('en') }), el('span', { class: 'track' }, fill));
  }));
}

function renderChange(d) {
  $('#held').hidden = false;
  changeView.data = d;
  if (d.status !== 'waiting') { changeEnded(d.status); return; }
  const w = changeView.words = wording(d);
  const p = d.preview;
  const c = state.connections.find(x => x.name === d.connection);
  $('#view-change').classList.toggle('danger', !!w.danger);
  $('#change-title').replaceChildren(w.what + ' on ', el('em', { text: d.connection }), w.tail || '');
  $('#rail-name').textContent = d.connection;
  $('#ask-conn').replaceChildren(...(c ? [ladder(accessOf(c), asksFirst(c)), el('span', { class: 'visually-hidden', text: accessWords(c) })] : []));
  $('#rail-about').textContent = c ? c.description || '' : '';
  $('#rail-why').replaceChildren(...(w.short ? [el('b', { text: 'Why you are asked' }), 'The query needs more time than this connection allows.']
    : [el('b', { text: 'Why you are asked' }), d.connection + ' asks you before each change.']));
  $('#ask-from').textContent = 'Your agent is asking';
  $('#held').className = 'sheet';
  $('#held-label').textContent = w.state;

  const sql = el('wa-code-highlighter', { language: 'sql', wrap: true, 'without-dedent': true, class: 'sql' });
  sql.code = d.sql || '';
  const statement = line('Statement', null, sql);
  const effect = w.effect.length ? [el('p', {}, w.effect)] : [], rows = [], notes = [];
  const cascades = d.cascades || [];
  if (cascades.length && w.verb) {
    const fate = x => (x.rows === null ? 'may be ' : '') + (x.effect === KEY_ONLY ? 'reference changed' : 'deleted') + ', through a foreign key';
    effect.push(meter([{ name: (d.tables || []).join(', '), rows: d.affectedRows, note: { Delete: 'deleted', Add: 'added', Change: 'changed' }[w.verb] + ', named in the statement' },
      ...cascades.map(x => ({ name: x.table, rows: x.rows, calm: x.effect === KEY_ONLY && w.danger, note: fate(x) }))]));
  }
  if (p && (p.rows || []).length) {
    const both = p.rows.some(r => r.before && r.after);
    const box = el('div', { class: 'tbl' });
    let mode = null, full = null;
    changeView.full = false;
    if (p.rows.some(r => [r.before, r.after].some(x => x && x.some(v => String(v ?? '').length > LONG)))) {
      full = el('button', { type: 'button', class: 'link', text: 'Show full values' });
      full.addEventListener('click', () => { changeView.full = !changeView.full; full.textContent = changeView.full ? 'Shorten long values' : 'Show full values'; diff(box, p); });
    }
    if (both) {
      mode = el('button', { type: 'button', class: 'link', text: 'Show line by line' });
      mode.addEventListener('click', () => { changeView.split = !changeView.split; mode.textContent = changeView.split ? 'Show side by side' : 'Show line by line'; diff(box, p); });
    }
    changeView.split = false;
    diff(box, p);
    const wide = p.columns.length > 9 ? el('small', { text: p.columns.length + ' columns, scroll sideways' }) : null;
    rows.push(line(both ? 'Before and after' : (p.rows.length + (p.notShown || 0) === 1 ? 'The row' : 'The rows') + (cascades.length ? ' in ' + some((d.tables || []).map(plainName), 2) : ''), el('span', { class: 'views' }, mode, full, wide), box));
  } else {
    const reads = (d.reads || []).map(x => ({ name: x.table + (x.alias ? ' (' + x.alias + ')' : ''), note: x.how, rows: x.rows, about: true }));
    if ((d.facts || []).length) effect.push(el('dl', { class: 'facts' }, d.facts.flatMap(([k, v]) => [el('dt', { text: k }), el('dd', { text: v })])));
    if (d.runSeconds > 0 && reads.length) {
      const product = reads.reduce((x, y) => x * Math.max(1, y.rows), 1);
      if (reads.length > 1) effect.push(el('p', {}, el('b', { class: 'calm', text: 'Up to ' + product.toLocaleString('en', { notation: 'compact', compactDisplay: 'long', maximumFractionDigits: 0 }) + ' combinations' }), ': the steps of the join multiply. These are the database’s estimates.'));
      effect.push(meter(reads));
    } else if (d.previewText && !(d.facts || []).length) notes.push(d.previewText);
  }
  if (p && p.note && p.note !== d.previewText) notes.push(p.note);
  if (notes.length) rows.push(line('Note', null, notes.map(t => el('p', { text: t }))));
  const parts = [effect.length ? line(w.short ? 'What it reads' : 'What changes', null, ...effect) : null, Object.assign(line('If you run it', null, el('p', {}, w.after)), { className: 'line if-run' }), ...rows, statement].filter(Boolean);
  $('#evidence').replaceChildren(...parts);

  $('#change-count').textContent = '';
  $('#change-answer').hidden = false;
  $('#change-after').hidden = true;
  $('#change-message').value = '';
  $('#note-row').hidden = true;
  $('#note-btn').hidden = false;
  $('#change-approve').replaceChildren(w.button, !w.short ? '' : el('span', { class: 'kbd', 'aria-hidden': 'true', text: /Mac/.test(navigator.platform) ? '⌘↵' : 'Ctrl ↵' }));
  $('#change-approve').setAttribute('variant', w.danger ? 'danger' : 'brand');
  arm();
  $('#change-title').focus();
  changeView.total = Math.max(1, d.secondsLeft);
  changeView.deadline = Date.now() + d.secondsLeft * 1000;
  tickChange();
  changeView.timer = setInterval(tickChange, 1000);
  changeView.poll = setInterval(pollChange, 3000);
}

/**
 * The window pops up over other work, so a click or key meant for that work must not answer: the buttons
 * wait for 700 ms without typing. They stay focusable, so focus is never lost to the page.
 */
function arm() {
  clearTimeout(changeView.arming);
  changeView.armed = false;
  const buttons = [$('#change-approve'), $('#change-reject')];
  for (const b of buttons) { b.classList.add('unarmed'); }
  changeView.arming = setTimeout(() => {
    changeView.armed = true;
    for (const b of buttons) { b.classList.remove('unarmed'); }
  }, 700);
}

const LONG = 48;

/** Two long values, cut down to where they differ, so that the difference is never what gets cut off. */
function aroundChange(a, b) {
  if (changeView.full || typeof a !== 'string' || typeof b !== 'string' || Math.max(a.length, b.length) <= LONG) return [a, b];
  let i = 0, j = 0;
  while (i < Math.min(a.length, b.length) && a[i] === b[i]) i++;
  while (j < Math.min(a.length, b.length) - i && a[a.length - 1 - j] === b[b.length - 1 - j]) j++;
  const from = i > 14 ? i - 10 : 0, keep = j > 14 ? j - 10 : 0;
  const cut = v => (from ? '…' : '') + v.slice(from, v.length - keep) + (keep ? '…' : '');
  return [cut(a), cut(b)];
}

/** A cell's value. Short ones never break, so a key or a date is always read whole. */
function cell(v, cls) {
  const span = value(v, cls);
  if (span.textContent.length > LONG) span.classList.add('wrap');
  return span;
}

const shorten = v => (changeView.full || typeof v !== 'string' || v.length <= LONG ? v : v.slice(0, LONG - 1) + '…');

/** The rows: old → new in each changed cell, or every row before and after. */
function diff(box, p) {
  const keys = new Set(p.keyColumns || []);
  const split = changeView.split;
  const numeric = p.columns.map((c, i) => p.rows.every(r => [r.before, r.after].every(x => !x || x[i] === null || /^-?\d+(\.\d+)?$/.test(String(x[i])))));
  const cls = (i, extra) => [keys.has(p.columns[i]) ? 'pk' : '', numeric[i] ? 'num' : '', extra || ''].join(' ').trim() || null;
  const body = el('tbody');
  for (const r of p.rows) {
    if (split && r.before && r.after) {
      for (const side of ['before', 'after']) {
        body.append(el('tr', { class: side }, el('td', { class: 'sign', text: side === 'before' ? '−' : '+' }),
          p.columns.map((c, i) => {
            const changed = !same(r.before[i], r.after[i]);
            return el('td', { class: cls(i, changed ? 'hl' : '') }, cell(changed ? aroundChange(r.before[i], r.after[i])[side === 'before' ? 0 : 1] : shorten(r[side][i])));
          }), el('td', { class: 'fill' })));
      }
      continue;
    }
    body.append(el('tr', { class: !r.after ? 'removed' : !r.before ? 'added' : null }, p.columns.map((c, i) => {
      const changed = r.before && r.after && !same(r.before[i], r.after[i]);
      const td = el('td', { class: cls(i) });
      const [was, is] = changed ? aroundChange(r.before[i], r.after[i]) : [];
      if (changed) td.append(cell(was, 'old'), el('span', { class: 'arrow', text: '→' }), cell(is, 'new'));
      if (changed && $('.wrap', td)) td.classList.add('stack');
      if (!changed) td.append(cell(shorten((r.before || r.after)[i])));
      return td;
    }), el('td', { class: 'fill' })));
  }
  const alike = p.rows.filter(r => r.before && r.after && p.columns.every((c, i) => same(r.before[i], r.after[i]))).length;
  box.replaceChildren(el('table', {}, el('thead', {}, el('tr', {}, split ? el('th') : null, p.columns.map((c, i) => el('th', { class: cls(i), text: c })), el('td', { class: 'fill' }))), body),
    ...(p.notShown > 0 ? [el('p', { class: 'tbl-more', text: 'And ' + count(p.notShown, 'more row') + ', not shown.' })] : []),
    ...(alike ? [el('p', { class: 'tbl-more', text: count(alike, 'row') + ' differ' + (alike === 1 ? 's' : '') + ' only in a part that is not shown here.' })] : []));
}

function tickChange() {
  const left = Math.max(0, Math.round((changeView.deadline - Date.now()) / 1000));
  $('#change-timer').textContent = Math.floor(left / 60) + ':' + String(left % 60).padStart(2, '0');
  $('#change-bar').style.width = 100 * left / changeView.total + '%';
  $('#view-change').classList.toggle('late', left <= 30);
  if (left === 60 || left === 30) $('#change-spoken').textContent = left + ' seconds left to answer';
}

// A database's own message often ends without a full stop.
function sentence(text) {
  return text && !/[.!?]$/.test(text) ? text + '.' : text;
}

function changeEnded(status, message) {
  stopChangeTimers();
  const [cls, title, text] = ENDED[status] || ENDED.lost;
  $('#change-answer').hidden = true;
  $('#change-after').hidden = false;
  $('#ask-from').textContent = { expired: 'Expired', withdrawn: 'Withdrawn', dismissed: 'Not answered', lost: 'Lost contact', gone: 'Ended' }[ENDED[status] ? status : 'lost'] || 'Answered';
  const w = changeView.words;
  $('#view-change').classList.remove('late');
  // A finished change is told in the past tense: "Deleted 215 rows from carts".
  const told = w && (w.short ? { done: 'The query ran', approved: 'The query is running' }[status] || 'The query did not run again'
    : status === 'done' && w.verb ? w.what.replace(/^(Delete|Add|Change)\b/, x => ({ Delete: 'Deleted', Add: 'Added', Change: 'Changed' }[x])).replace(/ and (delete|change) /, ' and $1d ')
    : title + ': ' + w.what.charAt(0).toLowerCase() + w.what.slice(1)) + ' on ';
  if (w && $('#evidence h2')) setText($('#evidence h2'), { done: w.short ? 'What it was estimated to read' : 'What changed', approved: $('#evidence h2').textContent }[status] || (w.short ? 'What it would read' : 'What it asked for'));
  if (status === 'done' && !w.short && w.verb && $('#evidence .ans > p')) $('#evidence .ans > p').replaceChildren(...wording(changeView.data, true).effect);
  $('#change-title').replaceChildren(told || title, ...(w ? [el('em', { text: changeView.data.connection })] : []));
  $('#change-told').textContent = status === 'done' ? 'The agent has the result.' : status === 'rejected' && String($('#change-message').value || '').trim() ? 'The agent was told not to run it, with your note.' : text;
  $('#held').className = 'sheet ' + cls;
  $('#held').hidden = !w;
  $('#rail-why').replaceChildren();
  const reads = w && w.short;
  $('#held-label').textContent = { approved: reads ? 'Approved. Running.' : 'Approved. Running for real.', done: reads ? [sentence(message), 'It only read, so nothing was changed.'].filter(Boolean).join(' ') : 'Done and saved in the database.',
    failed: [sentence(message), reads ? 'It only read, so nothing was changed.' : changeView.data && changeView.data.affectedRows >= 0 ? 'Nothing has changed.' : 'Check the table before trying again: a schema change can’t be rolled back.'].filter(Boolean).join(' '),
    lost: 'This is what it asked for.', gone: 'This is what it asked for.' }[ENDED[status] ? status : 'lost'] || 'Nothing has changed.';
  $('#change-title').focus();
  if (state) {
    state.change = null;
    render();
  }
  if ((status === 'done' || status === 'rejected') && changeView.id === openedForChange) {
    openedForChange = null;
    setTimeout(() => window.close(), 1800);
  }
}

/** After an approval: waits for what the database really did, for as long as it runs, and says so. */
async function followChange() {
  const id = changeView.id, started = Date.now();
  const what = $('#held-label').textContent;
  let misses = 0;
  for (;;) {
    const ran = Math.round((Date.now() - started) / 1000);
    await new Promise(resolve => setTimeout(resolve, ran < 5 ? 400 : 1000));
    if (changeView.id !== id || view !== 'change') return;
    try {
      const d = await api('GET', '/api/changes/' + encodeURIComponent(id));
      misses = 0;
      if (d.outcome) { changeEnded(d.outcome.ok ? 'done' : 'failed', d.outcome.message); return; }
    } catch (e) {
      if (e instanceof SignedOut) return;
      misses++;
    }
    if (misses > 5) { changeEnded('lost'); return; }
    if (ran >= 2) $('#held-label').textContent = what + ' ' + ran + ' seconds so far.';
  }
}

function barText() {
  setText($('#change-count'), '');
}

async function answerChange(approve) {
  const buttons = [$('#change-approve'), $('#change-reject')];
  const btn = approve ? buttons[0] : buttons[1];
  if (btn.loading || $('#change-answer').hidden || Date.now() >= changeView.deadline) return;
  if (!changeView.armed) {
    $('#change-count').textContent = 'That only brought this window forward. Try again if you meant it.';
    setTimeout(barText, 5000);
    return;
  }
  changeView.armed = false;
  btn.loading = true;
  try {
    const r = await api('POST', '/api/changes/' + encodeURIComponent(changeView.id) + (approve ? '/approve' : '/reject'), { note: String($('#change-message').value || '') });
    changeEnded(r.status);
    if (r.status === 'approved') followChange();
  } catch (e) {
    if (e instanceof SignedOut) return;
    changeView.armed = true;
    if (/no longer waiting/.test(e.message)) changeEnded('gone'); else toast(e.message, 'err');
  } finally {
    btn.loading = false;
  }
}

// ------------------------------------------------------------------ editors

function renderEditor() {
  const cl = state.client;
  $('#editor-command').textContent = cl.command;
  $('#editor-command-copy').value = cl.command;
  $('#editor-nojar').hidden = !!cl.fromJar;
  const here = cl.clients.filter(c => c.found || c.state !== 'none');
  const absent = cl.clients.filter(c => !here.includes(c));
  $('#editor-list').replaceChildren(...here.map(c => editorRow(c, cl.fromJar)));
  $('#editor-list').hidden = !here.length;
  $('#editor-absent').hidden = !absent.length;
  $('#editor-absent summary').textContent = 'Not found here: ' + absent.map(c => c.label).join(', ');
  $('#editor-absent-list').replaceChildren(...absent.map(c => editorRow(c, cl.fromJar)));
}

function editorRow(c, fromJar) {
  const [kind, word] = { added: ['ok', 'Added'], outdated: ['warn', 'Points to an older install'], other: ['warn', 'Has another server called “safer-sql-mcp”'] }[c.state] || ['', 'Not added'];
  let allow = null;
  if (c.id === 'claude-code' && c.state !== 'added' && !c.cannotAdd) {
    allow = el('wa-checkbox', { checked: true, class: 'full', hint: 'For writes, only while every connection asks you first. Also keeps its file tools out of the password folder.' }, 'Skip Claude Code’s own permission prompt for this server');
  }
  const acts = el('div', { class: 'acts' });
  const act = (label, action, attrs, extra) => {
    const b = el('wa-button', Object.assign({ size: 's', text: label }, attrs));
    b.addEventListener('click', () => editorAction(c, action, b, extra ? extra() : {}));
    acts.append(b);
  };
  if (fromJar && (c.state === 'added' || c.state === 'outdated')) act('Remove', 'remove', { appearance: 'plain' });
  if (fromJar && !c.cannotAdd && c.state !== 'added') {
    act({ outdated: 'Update', other: 'Replace' }[c.state] || 'Add', 'add', { variant: 'brand', appearance: 'outlined' },
      () => ({ replace: c.state === 'other', allowReadTools: allow ? allow.checked : true }));
  }
  return el('li', { class: 'ed' },
    el('strong', { text: c.label }), el('span', { class: 'state ' + kind, text: word }), acts,
    c.cannotAdd ? el('p', { class: 'hint full', text: c.cannotAdd }) : null, allow,
    el('details', { class: 'more full' }, el('summary', { text: 'Set it up by hand' }),
      c.where ? el('p', { class: 'hint', text: c.id === 'claude-code' ? 'Run in a terminal:' : 'Add to ' + c.where }) : null,
      el('div', { class: 'copyable' }, el('pre', { class: 'code', text: c.manual }), el('wa-copy-button', { value: c.manual, 'copy-label': 'Copy' }))));
}

// ------------------------------------------------------------------ settings

const LIMIT_FIELDS = [['maxRows', 'Rows per query', 'rows', 1, 10000], ['queryTimeoutSeconds', 'Stop a query after', 'seconds', 1, 3600],
  ['maxApprovedQueryTimeoutSeconds', 'Longest run I can approve', 'seconds', 0, 3600, 'A query that hits the limit asks you first. 0 never asks.'],
  ['maxAffectedRows', 'Rows one change may touch', 'rows', 1], ['maxCellChars', 'Text per cell', 'characters', 10],
  ['maxResponseKb', 'Size of one answer', 'KB', 1, 10240], ['lockWaitTimeoutSeconds', 'Wait for a lock', 'seconds', 1, 3600]];

function settingsForm() {
  const defaults = {};
  for (const [k] of LIMIT_FIELDS) if ($('#s-' + k)) defaults[k] = String($('#s-' + k).value);
  return { defaults, audit: { enabled: $('#s-auditEnabled').checked, logSql: $('#s-logSql').checked, file: $('#s-auditFile').value || '' },
    agentProposals: $('#s-agentProposals').checked, approveIn: $('#s-approveInEditor').checked ? 'editor' : state.approveIn === 'chat' ? 'chat' : 'window' };
}

function renderSettings() {
  $('#s-limits').replaceChildren(...LIMIT_FIELDS.filter(([k]) => state.defaults[k] !== undefined).map(([k, label, unit, min, max, help]) =>
    el('div', { class: 'set-row' }, el('div', {}, el('strong', { text: label }), help ? el('p', { text: help }) : null),
      el('span', { class: 'unit' }, el('wa-input', { type: 'number', size: 's', id: 's-' + k, 'aria-label': label + ', ' + unit, min, max, value: String(state.defaults[k]), 'without-spin-buttons': true }), unit))));
  $('#s-auditEnabled').checked = !!state.audit.enabled;
  $('#s-logSql').checked = !!state.audit.logSql;
  $('#s-auditFile').value = state.audit.file || '';
  $('#s-agentProposals').checked = !!state.agentProposals;
  $('#s-approveInEditor').checked = state.approveIn === 'editor';
  $('#settings-bar').hidden = true;
  setTimeout(() => { settingsStart = JSON.stringify(settingsForm()); });
}

async function saveSettings() {
  for (const [k] of LIMIT_FIELDS) {
    const input = $('#s-' + k);
    if (input && !input.checkValidity()) {
      const [, label, unit, min, max] = LIMIT_FIELDS.find(f => f[0] === k);
      $('#settings-status').textContent = label + ': ' + (max ? min + ' to ' + max.toLocaleString('en') : 'at least ' + min) + ' ' + unit + '.';
      $('#settings-status').className = 'err-t';
      input.focus();
      return;
    }
  }
  const btn = $('#settings-save');
  btn.loading = true;
  try {
    const r = await api('PUT', '/api/settings', settingsForm());
    savedMessage('Settings saved.', r, ' They apply now.');
    $('#settings-bar').hidden = true;
    await refresh();
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  } finally {
    btn.loading = false;
  }
}

// ------------------------------------------------------------------ events

function wire() {
  for (const id of ['type', 'reach', 'storage', 'access', 'scope']) radioField(F(id));
  for (const a of $$('#nav a')) {
    a.addEventListener('click', ev => {
      ev.preventDefault();
      if (a.dataset.view === 'change') { if (state.change) showChange(state.change.id); } else leaveTo(a.dataset.view);
    });
  }
  $('#add-btn').addEventListener('click', () => openWizard(null));
  $('#empty-editors-btn').addEventListener('click', () => leaveTo('editor'));
  $('#reason-all').addEventListener('click', () => { $('#proposal-reason').classList.remove('short'); $('#reason-all').hidden = true; });
  $('#p-none').addEventListener('click', () => {
    F('storage').value = F('storage').value === 'none' ? 'file' : 'none';
    updateStorageRows();
    updateForm();
  });
  $('#empty-add-btn').addEventListener('click', () => openWizard(null));
  for (const e of ['input', 'wa-clear']) $('#filter').addEventListener(e, renderRows);
  $('#copy-command').addEventListener('click', async () => {
    try { await navigator.clipboard.writeText(state.client.setupCommand); toast('Copied: ' + state.client.setupCommand); } catch { toast(state.client.setupCommand); }
  });
  $('#close-btn').addEventListener('click', async () => {
    if (!(await mayLeave())) return;
    closing = true;
    try { await api('POST', '/api/shutdown', {}); } catch { /* already stopped */ }
    storageSet(TOKEN_KEY, null);
    showView('stopped');
    window.close();
  });
  const settingsChanged = () => { $('#settings-bar').hidden = JSON.stringify(settingsForm()) === settingsStart; $('#settings-status').textContent = 'You have unsaved changes.'; $('#settings-status').className = ''; };
  for (const e of ['input', 'change']) $('#settings-form').addEventListener(e, settingsChanged);
  $('#settings-save').addEventListener('click', saveSettings);
  $('#settings-undo').addEventListener('click', renderSettings);

  // One connection
  // Password managers may fill a field with an event that does not leave the component, so nothing here would hear it.
  for (const input of $$('#view-edit wa-input')) {
    input.shadowRoot.addEventListener('input', ev => { if (!ev.composed) input.dispatchEvent(new InputEvent('input', { bubbles: true, composed: true })); });
  }
  F('storage').addEventListener('change', updateStorageRows);
  F('access').addEventListener('change', updateAccessRows);
  F('reach').addEventListener('change', () => { updateTunnelRows(); refreshPasswordStep(); });
  F('type').addEventListener('change', () => { updateTypeRows(); schemaHint(); refreshPasswordStep(); });
  for (const n of ['host', 'port', 'user', 'tunnel']) F(n).addEventListener('change', refreshPasswordStep);
  // A result belongs to the address and login it was tested with.
  for (const n of ['host', 'port', 'user', 'tunnel', 'type', 'reach', 'password', 'database']) for (const e of ['input', 'change']) F(n).addEventListener(e, ev => { if (e === 'input' || ev.isTrusted) $('#test-result').replaceChildren(); });
  F('password').addEventListener('input', () => {
    // A new password typed while "keep" is selected would be ignored on save; move to secure storage.
    if (F('storage').value === 'keep' && fval('password') && wiz.existing && wiz.existing.password.kind === 'plain') {
      F('storage').value = 'file';
      updateStorageRows();
    }
  });
  for (const e of ['input', 'change']) $('#view-edit').addEventListener(e, () => { wiz.failed = false; wiz.saveAnyway = false; updateForm(); });
  $('#test-btn').addEventListener('click', testConnection);
  $('#save-btn').addEventListener('click', saveWizard);
  $('#reject-btn').addEventListener('click', rejectProposal);
  $('#edit-cancel').addEventListener('click', () => leaveTo('connections'));
  $('#edit-back').addEventListener('click', () => leaveTo('connections'));
  $('#d-delete').addEventListener('click', () => deleteConnection(wiz.existing));
  $('#proposal-details').addEventListener('click', () => {
    $('#form').hidden = false;
    $('#proposal-details').hidden = true;
    for (const s of $$('.sec')) s.open = false;
    $('.sec > summary').focus();
  });
  for (const e of ['input', 'wa-clear']) $('#schema-filter').addEventListener(e, () => {
    const q = String($('#schema-filter').value || '').trim().toLowerCase();
    for (const b of $$('#schema-checks wa-checkbox')) b.hidden = !!q && !b.dataset.name.includes(q);
  });

  // Edits outside the page
  $('#edited-later-btn').addEventListener('click', () => { $('#edited-dialog').open = false; });
  $('#edited-apply-btn').addEventListener('click', () => answerEdits('confirm'));
  $('#edited-undo-btn').addEventListener('click', () => answerEdits('undo'));

  // The agent asks
  $('#change-approve').addEventListener('click', () => answerChange(true));
  $('#change-reject').addEventListener('click', () => answerChange(false));
  $('#change-approve').addEventListener('blur', barText);
  $('#note-btn').addEventListener('click', () => { $('#note-row').hidden = false; $('#note-btn').hidden = true; $('#change-message').focus(); });
  $('#ask-back').addEventListener('click', () => showView('connections'));
  addEventListener('focus', () => { if (view === 'change' && !$('#change-answer').hidden) arm(); });
  addEventListener('keydown', ev => {
    if (view === 'change' && !$('#change-answer').hidden) {
      if (!changeView.armed) arm();
      if (ev.key === 'Escape') $('#change-reject').focus();
      else if (ev.key === 'Enter' && (ev.metaKey || ev.ctrlKey) && !ev.repeat) {
        ev.preventDefault();
        // The same keys send a chat message, so they never write anything: they only move to the button. A slow read may run.
        const elsewhere = $('#view-change').contains(document.activeElement) && document.activeElement.closest('#change-answer') && document.activeElement !== $('#change-approve');
        if (changeView.words.short && !elsewhere) answerChange(true);
        else { $('#change-approve').focus(); $('#change-count').textContent = 'Press Enter to run it.'; }
      }
    } else if (view === 'edit' && (ev.metaKey || ev.ctrlKey) && (ev.key === 's' || ev.key === 'Enter')) {
      ev.preventDefault();
      if (!$('#save-btn').disabled) saveWizard();
    }
  });
}

async function start() {
  wire();
  if (!(await signIn())) {
    showView('signedout');
    return;
  }
  holdWindow();
  try {
    await refresh();
    if (openedForChange) {
      await showChange(openedForChange);
      return;
    }
    showView(view);
    if (openedFor && state.proposal && state.proposal.id === openedFor) reviewProposal(state.proposal);
    else if (openedFor) toast('That proposal is no longer open: it was answered, replaced or expired.', 'err');
    else if (state.unconfirmed) $('#edited-dialog').open = true;
    testAll();
  } catch (e) {
    if (!(e instanceof SignedOut)) {
      showView('signedout');
      $('#signedout-text').textContent = e.message;
    }
  }
}

start();
