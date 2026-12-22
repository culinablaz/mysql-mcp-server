// Setup UI for mysql-mcp-server, on Web Awesome components served from the jar. No inline code (the
// page's CSP forbids it), and text is only ever set with textContent, so nothing from the config or
// from the agent can become markup.
import { registerIconLibrary, setBasePath } from '/wa/webawesome.js';
import '/wa/components/badge/badge.js';
import '/wa/components/button/button.js';
import '/wa/components/callout/callout.js';
import '/wa/components/card/card.js';
import '/wa/components/checkbox/checkbox.js';
import '/wa/components/code-highlighter/code-highlighter.js';
import '/wa/components/copy-button/copy-button.js';
import '/wa/components/details/details.js';
import '/wa/components/dialog/dialog.js';
import '/wa/components/divider/divider.js';
import '/wa/components/drawer/drawer.js';
import '/wa/components/dropdown/dropdown.js';
import '/wa/components/dropdown-item/dropdown-item.js';
import '/wa/components/icon/icon.js';
import '/wa/components/input/input.js';
import '/wa/components/option/option.js';
import '/wa/components/radio/radio.js';
import '/wa/components/radio-group/radio-group.js';
import '/wa/components/select/select.js';
import '/wa/components/spinner/spinner.js';
import '/wa/components/step/step.js';
import '/wa/components/stepper/stepper.js';
import '/wa/components/switch/switch.js';
import '/wa/components/tag/tag.js';
import '/wa/components/tag-input/tag-input.js';
import '/wa/components/textarea/textarea.js';
import '/wa/components/tooltip/tooltip.js';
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
const TOKEN_KEY = 'mysql-mcp-setup-token';
const STEP_NAMES = ['connect', 'databases', 'access', 'review'];
const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;

let token = null;
let state = null;
let view = 'connections';
let openedFor = null; // the proposal this tab was opened to review
let openedForChange = null; // the change this window was opened to approve
let closing = false; // the Close button was pressed, so the window lets the server go
const tested = new Map(); // connection name -> last test result in this page
const changeView = { id: null, timer: null, poll: null, deadline: 0, total: 0, data: null };
const wiz = { step: 0, original: null, existing: null, tested: null, proposal: null, schemas: [] };
let drawerConn = null;
const ESCALATION_NOTES = {
  access: 'Lets the agent change more than before.',
  schemas: 'Lets the agent reach more databases.',
  sslMode: 'Less encryption: the login and data are easier to intercept on the network.',
  allowPublicKeyRetrieval: 'Without TLS, a fake server could ask for the password in a form it can read. Only for local databases.',
  denyTableData: 'Lets the agent read rows it could not read before.',
  maskColumns: 'Lets the agent see values that were masked.',
};
const COMMAND_NOTE = 'Runs this command on your computer. Read it before you test or save.';
const FIELD_LABELS = {
  description: 'Description', type: 'Database type', host: 'Host', port: 'Port', tunnel: 'Tunnel command', user: 'User', database: 'Default database',
  access: 'Access', schemas: 'Databases allowed', sslMode: 'Encryption (TLS)', allowPublicKeyRetrieval: 'Public key retrieval',
  denyTableData: 'Tables whose rows are blocked', maskColumns: 'Masked columns',
  privacyReviewed: 'Privacy review done',
};
const ACCESS = {
  'read-only': ['Read only', 'success'],
  'read-write': ['Read & write', 'warning'],
  ddl: ['Read, write & schema', 'danger'],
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

const icon = name => el('wa-icon', { name });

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

function accessLabel(access) {
  return (ACCESS[access] || [access])[0];
}

function accessBadge(access) {
  const [label, variant] = ACCESS[access] || [access, 'neutral'];
  return el('wa-badge', { variant, appearance: 'filled-outlined', pill: true, text: label });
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
function ask(title, text, yesLabel) {
  const d = $('#confirm');
  $('#confirm-title').textContent = title;
  $('#confirm-text').textContent = text;
  $('#confirm-yes').textContent = yesLabel;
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
    throw new Error('The setup page is not running any more. Ask your agent to open it again, or run mysql-mcp-server.');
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
    api('GET', '/api/state').then(s => { state = s; renderEdited(); }).catch(() => {});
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
function savedMessage(what, r) {
  const problems = Object.entries((r && r.problems) || {});
  if (problems.length) {
    toast('Saved, but the server could not load ' + problems.map(([k, v]) => k + ': ' + v).join('; '), 'err');
    return;
  }
  toast(what + (state && state.hosted ? ' The agent can use it now.' : ' A running server picks it up within a few seconds.'));
}

// ------------------------------------------------------------------ views

const SIGNED_IN = ['connections', 'change', 'editor', 'settings'];

function showView(name) {
  for (const v of $$('.view')) v.hidden = v.id !== 'view-' + name;
  const signedIn = SIGNED_IN.includes(name);
  document.body.classList.toggle('signed-out', !signedIn);
  if (signedIn) {
    if (name !== 'change') stopChangeTimers();
    view = name;
    for (const a of $$('#nav a')) a.classList.toggle('active', a.dataset.view === name);
  }
}

function render() {
  renderConnections();
  renderEditor();
  renderSettings();
  $('#nav-change').hidden = !state.change && view !== 'change';
}

function renderConnections() {
  const banners = $('#banners');
  banners.replaceChildren();
  const banner = (variant, iconName, text) => el('wa-callout', { variant }, el('wa-icon', { slot: 'icon', name: iconName }), text);
  if (state.loadError) {
    banners.append(banner('danger', 'circle-xmark', state.loadError + ' The UI will not change the file until it is fixed.'));
  }
  for (const w of state.warnings || []) {
    if (/password is plain text/.test(w)) continue;
    banners.append(banner('warning', 'triangle-exclamation', w));
  }
  const plain = state.connections.filter(c => c.password.kind === 'plain').map(c => c.name);
  if (plain.length) {
    banners.append(banner('warning', 'key', (plain.length === 1 ? 'Connection ' : 'Connections ') + plain.join(', ')
      + (plain.length === 1 ? ' has its' : ' have their') + ' password in config.yaml as plain text. Edit '
      + (plain.length === 1 ? 'it' : 'them') + ' and choose "Save it on this computer" to move the password into its own file.'));
  }

  renderEdited();

  $('#change-banner').hidden = !state.change;
  if (state.change) {
    $('#change-banner-text').textContent = state.change.runSeconds > 0
      ? 'A query on “' + state.change.connection + '” ran too long. Your agent is waiting for you to say whether it may run longer.'
      : 'Your agent is waiting for your approval of ' + article(state.change.statementType) + ' ' + state.change.statementType
        + ' on “' + state.change.connection + '”.';
  }
  $('#proposal-banner').hidden = !state.proposal;
  if (state.proposal) {
    $('#proposal-banner-text').textContent = state.proposal.edit
      ? 'Your agent proposes changes to “' + state.proposal.name + '”.'
      : 'Your agent proposes a new connection, “' + state.proposal.name + '”.';
  }

  const none = state.connections.length === 0;
  $('#empty').hidden = !none;
  $('#list').hidden = none;
  $('#add-btn').hidden = none;
  $('#nav-count').textContent = none ? '' : String(state.connections.length);
  renderRows();
  $('#setup-command').textContent = state.client.setupCommand;
  $('#config-path').textContent = 'Config file: ' + state.configPath + (state.configExists ? '' : ' (created on first save)');
  if (drawerConn) {
    const c = state.connections.find(x => x.name === drawerConn);
    if (c) renderDrawer(c); else $('#drawer').open = false;
  }
}

function renderRows() {
  const q = ($('#filter').value || '').trim().toLowerCase();
  const f = $('#access-filter').value || 'all';
  const rows = state.connections.filter(c => (!q || (c.name + ' ' + (c.description || '')).toLowerCase().includes(q))
    && (f === 'all' || (f === 'read-only' ? accessOf(c) === 'read-only' : accessOf(c) !== 'read-only')));
  $('#rows').replaceChildren(...rows.map(row));
  $('#no-match').hidden = rows.length > 0 || state.connections.length === 0;
}

const grantCheckOn = c => accessOf(c) === 'read-only' && c.requireReadOnlyGrants === true;

function protections(c) {
  const tag = (iconName, text, variant) => el('wa-tag', { size: 's', appearance: 'outlined', variant: variant || null }, icon(iconName), text);
  const out = [];
  if ((c.maskColumns || []).length) out.push(tag('eye-slash', c.maskColumns.length + ' masked'));
  if ((c.denyTableData || []).length) out.push(tag('ban', c.denyTableData.length + ' blocked'));
  if (accessOf(c) !== 'read-only' && c.confirmChanges !== false) out.push(tag('shield-halved', 'asks first', 'brand'));
  if (accessOf(c) !== 'read-only' && c.confirmChanges === false) out.push(tag('triangle-exclamation', 'runs without asking', 'warning'));
  if (grantCheckOn(c)) out.push(tag('lock', 'read-only grants'));
  return out;
}

function testStatus(name) {
  const t = tested.get(name);
  if (!t) return el('span', { class: 'status' }, el('i'), el('span', {}, el('b', { text: 'Not tested' }), el('small', { text: 'Use Test to check it' })));
  if (t.running) return el('span', { class: 'status' }, el('wa-spinner'), el('span', {}, el('b', { text: 'Connecting…' })));
  return el('span', { class: 'status ' + t.kind }, el('i'), el('span', {}, el('b', { text: t.title }), el('small', { text: t.detail, title: t.detail })));
}

function row(c) {
  const menu = el('wa-dropdown', { placement: 'bottom-end' },
    el('wa-button', { slot: 'trigger', appearance: 'plain', size: 's', 'aria-label': 'Actions for ' + c.name }, icon('ellipsis-vertical')),
    el('wa-dropdown-item', { value: 'test' }, el('wa-icon', { slot: 'icon', name: 'bolt' }), 'Test'),
    el('wa-dropdown-item', { value: 'edit' }, el('wa-icon', { slot: 'icon', name: 'pen' }), 'Edit'),
    el('wa-divider'),
    el('wa-dropdown-item', { value: 'delete', variant: 'danger' }, el('wa-icon', { slot: 'icon', name: 'trash' }), 'Delete'));
  menu.addEventListener('wa-select', ev => {
    const action = ev.detail.item.value;
    if (action === 'test') testSaved(c);
    else if (action === 'edit') openWizard(c);
    else if (action === 'delete') deleteConnection(c);
  });
  const reach = c.tunnel ? ['terminal', c.tunnel] : ['server', (c.host || '') + ':' + (c.port || defaultPort(typeOf(c)))];
  const tr = el('tr', { class: 'clickable', tabindex: '0' },
    el('td', {}, el('div', { class: 'name' }, el('strong', { text: c.name }), c.description ? el('span', { class: 'muted', text: c.description }) : null)),
    el('td', {}, el('span', { class: 'reach' }, icon(reach[0]), el('span', { class: 'mono', text: reach[1] }))),
    el('td', {}, accessBadge(accessOf(c))),
    el('td', {}, (c.schemas || []).length ? el('span', { class: 'mono', text: c.schemas.join(', ') })
      : el('span', { class: 'muted', text: typeOf(c) === 'postgres' ? 'All in ' + c.database : c.database ? 'All (default ' + c.database + ')' : 'All' })),
    el('td', {}, el('div', { class: 'tags' }, protections(c).length ? protections(c) : el('span', { class: 'muted', text: '—' }))),
    el('td', {}, testStatus(c.name)),
    el('td', { class: 'act' }, menu));
  tr.addEventListener('click', ev => { if (!ev.target.closest('wa-dropdown')) openDrawer(c); });
  tr.addEventListener('keydown', ev => { if (ev.target === tr && (ev.key === 'Enter' || ev.key === ' ')) { ev.preventDefault(); openDrawer(c); } });
  return tr;
}

/** The banner for changes made to config.yaml outside the page that wait for the user. */
function renderEdited() {
  const u = state.unconfirmed;
  $('#edited-banner').hidden = !u;
  if (!u) {
    $('#edited-dialog').open = false;
    return;
  }
  $('#edited-summary').textContent = u.changes.length === 1
    ? '1 change gives the agent more access and is on hold.'
    : u.changes.length + ' changes give the agent more access and are on hold.';
  $('#edited-list').replaceChildren(...u.changes.map(editedItem));
  $('#edited-undo-btn').hidden = !u.canUndo;
}

/** "staging: access read-only -> read-write" as the connection, the setting and the old and new value. */
function editedItem(text) {
  const m = /^([^:]+): (.*)$/.exec(text);
  const [conn, rest] = m ? [m[1], m[2]] : [null, text];
  const arrow = /^(.*?)\s+(\S+) -> (\S+)$/.exec(rest);
  return el('li', {},
    conn ? el('span', { class: 'conn', text: conn }) : null,
    arrow ? [el('span', { text: arrow[1] }), el('span', { class: 'from', text: arrow[2] }), '→', el('span', { class: 'to', text: arrow[3] })]
      : el('span', { text: rest }));
}

// ------------------------------------------------------------------ one connection

function openDrawer(c) {
  drawerConn = c.name;
  renderDrawer(c);
  $('#drawer').open = true;
}

function renderDrawer(c) {
  $('#d-name').textContent = c.name;
  const [label, variant] = ACCESS[accessOf(c)] || [accessOf(c), 'neutral'];
  $('#d-access').textContent = label;
  $('#d-access').setAttribute('variant', variant);
  $('#d-desc').textContent = c.description || '';
  const kv = [];
  kv.push(['Database type', typeOf(c) === 'postgres' ? 'PostgreSQL' : 'MySQL or MariaDB']);
  if (c.tunnel) kv.push(['Tunnel', c.tunnel, true]); else kv.push(['Server', (c.host || '') + ':' + (c.port || defaultPort(typeOf(c))), true]);
  kv.push(['User', c.user || '', true], ['Password', passwordText(c.password)], [typeOf(c) === 'postgres' ? 'Database' : 'Default database', c.database || '(whole server)', !!c.database]);
  kv.push([typeOf(c) === 'postgres' ? 'Schemas allowed' : 'Databases allowed', (c.schemas || []).length ? c.schemas.join(', ') : 'all the account can see', (c.schemas || []).length > 0]);
  const extras = [];
  if (c.allowDrop) extras.push('DROP/TRUNCATE');
  if (c.allowCall) extras.push('CALL');
  if (grantCheckOn(c)) extras.push('refuses accounts that can write');
  if (accessOf(c) !== 'read-only') extras.push(c.confirmChanges !== false ? 'asks you before each change' : 'changes run without asking you');
  kv.push(['Access', accessLabel(accessOf(c)) + (extras.length ? ' · ' + extras.join(', ') : '')]);
  kv.push(['Encryption (TLS)', (c.sslMode || 'PREFERRED').toUpperCase()]);
  kv.push(['Masked columns', (c.maskColumns || []).length ? c.maskColumns.join(', ') : 'none', (c.maskColumns || []).length > 0]);
  if ((c.denyTableData || []).length) kv.push(['Rows blocked', c.denyTableData.join(', '), true]);
  const limits = Object.entries(c.limits || {});
  if (limits.length) kv.push(['Own limits', limits.map(([k, v]) => k + ' ' + v).join(', ')]);
  $('#d-kv').replaceChildren(...kv.flatMap(([k, v, mono]) => [el('dt', { text: k }), el('dd', { class: mono ? 'mono' : null, text: v })]));
  const t = tested.get(c.name);
  $('#d-test').replaceChildren(t && !t.running ? testCallout(t) : []);
}

function testCallout(t) {
  const variant = { ok: 'success', warn: 'warning', err: 'danger' }[t.kind];
  const iconName = { ok: 'circle-check', warn: 'triangle-exclamation', err: 'circle-xmark' }[t.kind];
  const body = el('div', { class: 'result-body' }, el('b', { text: t.title }), t.detail);
  appendTunnelOutput(body, t.tunnelOutput);
  return el('wa-callout', { variant, class: 'result' }, el('wa-icon', { slot: 'icon', name: iconName }), body);
}

async function testSaved(c) {
  tested.set(c.name, { running: true });
  renderRows();
  $('#d-test-btn').loading = drawerConn === c.name;
  let result;
  try {
    const r = await api('POST', '/api/test', { connection: connectionFromSaved(c), secret: { mode: 'keep' }, original: c.name });
    result = r.ok
      ? { kind: grantKind(r, c), title: r.product + ' ' + r.version, detail: r.advice }
      : { kind: 'err', title: 'Could not connect', detail: r.error, tunnelOutput: r.tunnelOutput };
  } catch (e) {
    if (e instanceof SignedOut) return;
    result = { kind: 'err', title: 'Could not test', detail: e.message };
  } finally {
    $('#d-test-btn').loading = false;
  }
  tested.set(c.name, result);
  renderRows();
  if (drawerConn === c.name) renderDrawer(c);
}

async function deleteConnection(c) {
  const extra = c.password.managed ? ' Its saved password is removed too.' : '';
  if (!(await ask('Delete “' + c.name + '”?', 'The agent can no longer use this connection.' + extra, 'Delete'))) return;
  try {
    const r = await api('DELETE', '/api/connections/' + encodeURIComponent(c.name));
    tested.delete(c.name);
    if (drawerConn === c.name) $('#drawer').open = false;
    savedMessage('Deleted ' + c.name + '.', r);
    await refresh();
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  }
}

// ------------------------------------------------------------------ editors

const EDITOR_STATES = {
  added: 'Added',
  outdated: 'Added for another jar or config',
  other: 'Has another “mysql” server',
};

function renderEditor() {
  const cl = state.client;
  $('#editor-command').code = cl.command;
  $('#editor-nojar').hidden = !!cl.fromJar;
  // Tools found on this computer first.
  const rows = cl.clients.slice().sort((a, b) => Number(b.found || b.state !== 'none') - Number(a.found || a.state !== 'none'));
  $('#editor-list').replaceChildren(...rows.map(c => editorCard(c, cl.fromJar)));
}

function editorCard(c, fromJar) {
  const present = c.found || c.state !== 'none';
  const badge = c.state === 'added' ? el('wa-badge', { variant: 'success', pill: true, text: 'Added' })
    : c.state !== 'none' ? el('wa-badge', { variant: 'warning', appearance: 'filled-outlined', pill: true, text: EDITOR_STATES[c.state] })
      : present ? el('wa-badge', { variant: 'neutral', appearance: 'outlined', pill: true, text: 'Installed' })
        : el('wa-badge', { variant: 'neutral', appearance: 'outlined', pill: true, text: 'Not found' });
  const actions = el('div', { class: 'ed-actions' });
  let allow = null;
  if (c.id === 'claude-code' && c.state !== 'added' && !c.cannotAdd) {
    allow = el('wa-checkbox', { checked: true, size: 's' },
      'Let Claude Code run this server\'s tools without its own permission prompt (the write tools only while every connection has "Ask me before each change" on), and keep its file tools out of the password folder');
  }
  if (fromJar && !c.cannotAdd && c.state !== 'added') {
    const label = c.state === 'outdated' ? 'Update' : c.state === 'other' ? 'Replace' : 'Add';
    const add = el('wa-button', { size: 's', variant: present ? 'brand' : 'neutral', appearance: present ? 'accent' : 'outlined', text: label });
    add.addEventListener('click', () => editorAction(c, 'add', add, {
      replace: c.state === 'other', allowReadTools: allow ? allow.checked : true,
    }));
    actions.append(add);
  }
  if (fromJar && (c.state === 'added' || c.state === 'outdated')) {
    const drop = el('wa-button', { size: 's', variant: 'danger', appearance: 'outlined', text: 'Remove' });
    drop.addEventListener('click', () => editorAction(c, 'remove', drop, {}));
    actions.append(drop);
  }
  actions.append(el('wa-copy-button', { value: c.manual, 'copy-label': 'Copy the setup', 'success-label': 'Copied' }));
  const manual = el('wa-details', { summary: c.id === 'claude-code' ? 'Set up by hand: run in a terminal' : 'Set up by hand: add this to the file' },
    el('pre', { class: 'code select-all', text: c.manual }));
  return el('wa-card', { class: 'editor' + (present ? '' : ' absent') },
    el('div', { class: 'ed-head' }, el('strong', { text: c.label }), badge),
    c.where ? el('p', { class: 'mono muted small', text: c.where }) : null,
    allow,
    c.cannotAdd ? el('p', { class: 'hint', text: c.cannotAdd }) : null,
    manual,
    actions);
}

async function editorAction(c, action, btn, extra) {
  if (action === 'add' && c.state === 'other'
      && !(await ask('Replace the other “mysql” server?', c.label + ' already has a server called “mysql”. It is replaced by this one.', 'Replace'))) return;
  btn.loading = true;
  try {
    state.client = await api('POST', '/api/editors/' + encodeURIComponent(c.id), Object.assign({ action }, extra));
    renderEditor();
    toast(action === 'add' ? 'Added to ' + c.label + '. Restart it, or reload its MCP servers.' : 'Removed from ' + c.label + '.');
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  } finally {
    btn.loading = false;
  }
}

// ------------------------------------------------------------------ settings

const LIMIT_KEYS = ['maxRows', 'queryTimeoutSeconds', 'maxCellChars', 'maxResponseKb', 'lockWaitTimeoutSeconds', 'maxAffectedRows', 'maxApprovedQueryTimeoutSeconds'];

function renderSettings() {
  for (const [k, v] of Object.entries(state.defaults)) {
    const input = $('#s-' + k);
    if (input) input.value = String(v);
  }
  $('#s-auditEnabled').checked = !!state.audit.enabled;
  $('#s-logSql').checked = !!state.audit.logSql;
  $('#s-auditFile').value = state.audit.file || '';
  $('#s-agentProposals').checked = !!state.agentProposals;
  $('#s-approveInEditor').checked = state.approveIn === 'editor';
}

async function saveSettings() {
  const btn = $('#settings-save');
  const defaults = {};
  for (const k of Object.keys(state.defaults)) {
    const input = $('#s-' + k);
    if (!input) continue;
    if (!input.checkValidity()) { input.reportValidity(); return; }
    defaults[k] = input.value;
  }
  btn.loading = true;
  try {
    const r = await api('PUT', '/api/settings', {
      defaults,
      audit: { enabled: $('#s-auditEnabled').checked, logSql: $('#s-logSql').checked, file: $('#s-auditFile').value },
      agentProposals: $('#s-agentProposals').checked,
      approveIn: $('#s-approveInEditor').checked ? 'editor' : 'window',
    });
    savedMessage('Settings saved.', r);
    await refresh();
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  } finally {
    btn.loading = false;
  }
}

// ------------------------------------------------------------------ wizard

const F = name => $('#f-' + name);
const fval = name => String(F(name).value ?? '');
const reachTunnel = () => F('reach').value === 'tunnel';
/** What the form says about the database follows its type: the default port, and what "database" means. */
function updateTypeRows() {
  const type = F('type').value;
  const previous = F('type').dataset.shown;
  if (previous && previous !== type && Number(fval('port') || 0) === defaultPort(previous)) F('port').value = String(defaultPort(type));
  F('type').dataset.shown = type;
  const pg = type === 'postgres';
  // PostgreSQL connects to one database, so Test needs it: the field moves to the first step.
  const row = pg ? $('#database-row-connect') : $('#database-row-databases');
  if (F('database').parentElement !== row) row.append(F('database'));
  $('#database-row-connect').hidden = !pg;
  F('database').required = pg;
  F('database').label = pg ? 'Database' : 'Default database';
  F('database').hint = pg ? 'The database to connect to.'
    : 'Used for table names without a schema. Leave empty to cover the whole server.';
  F('database').placeholder = pg ? 'app' : 'none: the agent writes schema.table';
  F('allowPublicKeyRetrieval').hidden = pg;
  const step = $('#stepper wa-step[name="databases"]');
  step.firstChild.textContent = pg ? 'Schemas' : 'Databases';
  $('#schemas-title').textContent = pg ? 'Schemas the agent may use' : 'Databases the agent may use';
  $('#schemas-column').textContent = pg ? 'Schema' : 'Database';
  $('#schemas-hint').textContent = 'Run “Test connection” on the first step to pick from a list, or type names below. Leave empty to allow everything the account can see.';
  $('#schema-filter').placeholder = pg ? 'Filter schemas' : 'Filter databases';
  F('schemasExtra').label = pg ? 'Other schemas' : 'Other databases';
}
const tags = name => (F(name).value || []).map(s => String(s).trim()).filter(Boolean);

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

/** Opens the wizard on the agent's proposal: its settings filled in, its message and changes on top. */
function reviewProposal(p) {
  const saved = p.edit ? state.connections.find(c => c.name === p.name) : null;
  openWizard(saved, p);
}

function renderProposal(p) {
  $('#proposal-box').hidden = !p;
  $('#reject-btn').hidden = !p;
  $('#proposal-confirm').hidden = !(p && p.needsConfirmation);
  $('#proposal-confirm').checked = false;
  if (!p) return;
  $('#proposal-title').textContent = p.edit
    ? 'Your agent proposes changes to “' + p.name + '”. Nothing is saved until you save.'
    : 'Your agent proposes this connection. Nothing is saved until you save.';
  $('#proposal-reason').textContent = p.reason;
  const show = (ch, v) => (v === null || v === undefined || v === '' ? '(none)'
    : Array.isArray(v) ? (v.length ? v.join(', ') : ch.field === 'schemas' ? '(all)' : '(none)') : String(v));
  $('#proposal-changes').replaceChildren(...p.changes.map(ch => {
    const item = el('li', { class: ch.flag ? 'flag-' + ch.flag : null },
      el('span', { class: 'field', text: FIELD_LABELS[ch.field] || ch.field }),
      el('span', { class: 'vals' },
        p.edit ? [el('span', { class: 'from', text: show(ch, ch.from) }), '→'] : null,
        el('span', { class: 'to', text: show(ch, ch.to) })));
    if (ch.flag === 'escalation') item.append(el('small', { text: ESCALATION_NOTES[ch.field] || 'Gives the agent more than before.' }));
    if (ch.flag === 'address') item.append(el('small', { text: 'A different server or account: you will type the password again.' }));
    if (ch.flag === 'command') item.append(el('small', { text: COMMAND_NOTE + (p.edit ? ' You will type the password again.' : '') }));
    return item;
  }));
}

function openWizard(existing, proposal) {
  $('#drawer').open = false;
  wiz.step = 0;
  wiz.original = existing ? existing.name : null;
  wiz.existing = existing || null;
  wiz.tested = null;
  wiz.proposal = proposal || null;
  wiz.schemas = [];
  renderProposal(wiz.proposal);
  $('#wizard-title').textContent = proposal ? 'Review proposal' : existing ? 'Edit ' + existing.name : 'Add connection';
  $('#test-result').replaceChildren();
  wizardError('');
  $('#schema-checks').replaceChildren();
  $('#schema-pick').hidden = true;
  $('#schemas-hint').hidden = false;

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
  F('access').value = c.access || 'read-only';
  F('requireReadOnlyGrants').checked = !!c.requireReadOnlyGrants;
  F('allowDrop').checked = !!c.allowDrop;
  F('allowCall').checked = !!c.allowCall;
  F('confirmChanges').checked = c.confirmChanges !== false;
  F('denyTableData').value = (c.denyTableData || []).slice();
  F('maskColumns').value = (c.maskColumns || []).slice();
  F('privacyReviewed').checked = !!c.privacyReviewed;
  updateTypeRows();
  const limits = c.limits || {};
  for (const k of ['maxRows', 'queryTimeoutSeconds', 'maxAffectedRows']) {
    F('limit_' + k).value = limits[k] !== undefined ? String(limits[k]) : '';
  }
  $('#privacy-more').open = (c.denyTableData || []).length > 0 || (c.maskColumns || []).length > 0 || !!c.privacyReviewed || Object.keys(limits).length > 0;

  setupStorage(existing);
  $('#connect-more').open = F('storage').value !== 'file' || F('sslMode').value !== 'PREFERRED' || F('allowPublicKeyRetrieval').checked;
  updateAccessRows();
  showStep(0);
  $('#wizard').open = true;
  setTimeout(() => F('name').focus(), 150);
}

/** Whether host, port or user differ from the saved connection: then its password is not reused. */
function addressChanged() {
  const e = wiz.existing;
  return !!e && addressDiffers(e, {
    type: F('type').value, tunnel: reachTunnel() ? fval('tunnel') : '', host: fval('host'), port: fval('port'), user: fval('user'),
  });
}

const keepChoice = () => $('#f-storage wa-radio[value="keep"]');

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
      hint = 'Only used for “Test connection”; the server reads ' + p.name + '.';
    } else {
      mode = 'keep';
      keepChoice().hidden = false;
      $('#keep-detail').textContent = 'Currently: ' + passwordText(p) + '.';
      hint = p.kind === 'plain'
        ? 'Choose “Save it on this computer” to move it out of config.yaml; no need to type it again.'
        : 'Type a password only to test, or to save a new one.';
    }
  }
  F('storage').value = mode;
  $('#password-hint').textContent = hint;
  updateStorageRows();
}

function updateStorageRows() {
  const mode = F('storage').value;
  F('envName').hidden = mode !== 'env';
  F('password').disabled = mode === 'none';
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

function showStep(n) {
  wiz.step = n;
  for (const s of $$('#wizard .step')) s.hidden = Number(s.dataset.step) !== n;
  const steps = $$('#stepper wa-step');
  steps.forEach((s, i) => { s.completed = i < n; });
  $('#stepper').active = STEP_NAMES[n];
  $('#back-btn').hidden = n === 0;
  $('#next-btn').hidden = n === STEP_NAMES.length - 1;
  $('#save-btn').hidden = n !== STEP_NAMES.length - 1;
  wizardError('');
  if (n === STEP_NAMES.length - 1) renderSummary();
}

function wizardError(message) {
  $('#wizard-error-text').textContent = message || '';
  $('#wizard-error').hidden = !message;
}

function selectedSchemas() {
  const picked = $$('#schema-checks wa-checkbox').filter(c => c.checked).map(c => c.value);
  return schemaList(F('type').value, fval('database').trim(), [...picked, ...tags('schemasExtra')],
    (wiz.existing || (wiz.proposal && wiz.proposal.connection) || {}).schemas || []);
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
    schemas: selectedSchemas(),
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

function validateStep(n) {
  // A tag typed but not yet entered is added when its field loses focus.
  if (document.activeElement && document.activeElement.blur) document.activeElement.blur();
  const step = $('#wizard .step[data-step="' + n + '"]');
  for (const input of $$('wa-input, wa-select, wa-textarea, wa-tag-input', step)) {
    if (!input.disabled && !input.closest('[hidden]') && !input.hidden && !input.checkValidity()) {
      input.reportValidity();
      return false;
    }
  }
  if (n === 0) {
    const name = fval('name').trim();
    if (!NAME_RE.test(name)) {
      wizardError('Use letters, digits, - and _ for the name, starting with a letter or digit.');
      return false;
    }
    if (name !== wiz.original && state.connections.some(c => c.name === name)) {
      wizardError('There is already a connection named "' + name + '".');
      return false;
    }
    if (reachTunnel() && !fval('tunnel').includes('{port}')) {
      wizardError('Put {port} in the tunnel command where the local port goes, for example: kubectl port-forward svc/mysql {port}:3306');
      return false;
    }
    refreshPasswordStep();
    const s = secretFromForm();
    const p = wiz.existing ? wiz.existing.password : null;
    const canMove = p && ['plain', 'file'].includes(p.kind) && !addressChanged();
    if (s.mode === 'file' && !s.password && !canMove) {
      if (!addressChanged()) $('#connect-more').open = true;
      wizardError(addressChanged() ? 'The server or user changed: enter the password.'
        : 'Enter the password, or choose “No password” under Password storage.');
      return false;
    }
    if (s.mode === 'env' && !/^[A-Za-z_][A-Za-z0-9_]*$/.test(s.envName)) {
      $('#connect-more').open = true;
      wizardError('Enter the name of the environment variable, for example MYSQL_PASSWORD.');
      return false;
    }
  }
  return true;
}

async function testConnection() {
  const btn = $('#test-btn');
  const out = $('#test-result');
  const show = (variant, iconName, title, detail, tunnelOutput) => {
    const body = el('div', {}, el('b', { text: title }), detail || '');
    appendTunnelOutput(body, tunnelOutput);
    out.replaceChildren(el('wa-callout', { variant, class: 'result' }, el('wa-icon', { slot: 'icon', name: iconName }), body));
  };
  btn.loading = true;
  try {
    const body = { connection: connectionFromForm(), secret: secretFromForm(), original: wiz.original };
    if (proposedCommandUnconfirmed(body.connection)) {
      show('danger', 'circle-xmark', 'Not run yet',
        'Test runs the proposed tunnel command. Read it, then tick the box to confirm the highlighted changes.');
      $('#proposal-box').scrollIntoView({ block: 'nearest' });
      return;
    }
    if (wiz.proposal) body.confirmEscalation = $('#proposal-confirm').checked;
    const r = await api('POST', '/api/test', body);
    if (r.ok) {
      const risky = (F('access').value === 'read-only' && r.writePrivileges.length > 0) || r.riskyPrivileges.length > 0;
      const badge = grantBadge(r);
      show(r.refused ? 'danger' : risky ? 'warning' : 'success', r.refused ? 'circle-xmark' : risky ? 'triangle-exclamation' : 'circle-check',
        'Connected to ' + r.product + ' ' + r.version, el('div', {}, badge, el('p', { text: r.advice })));
      wiz.tested = r;
      fillSchemas(r.schemas);
      if (wiz.original) tested.set(wiz.original, { kind: r.refused ? 'err' : risky ? 'warn' : 'ok', title: r.product + ' ' + r.version, detail: r.advice });
    } else {
      show('danger', 'circle-xmark', 'Could not connect', r.error, r.tunnelOutput);
    }
  } catch (e) {
    if (e instanceof SignedOut) return;
    show('danger', 'circle-xmark', 'Could not test', e.message);
  } finally {
    btn.loading = false;
  }
}

/** ok, warn (can write on a read-only connection, or risky privileges) or err (the server refuses it). */
function grantKind(r, c) {
  if (r.refused) return 'err';
  const writes = accessOf(c) === 'read-only' && r.writePrivileges.length > 0;
  return writes || r.riskyPrivileges.length > 0 ? 'warn' : 'ok';
}

/** What the account's grants allow, as tags: read-only, can write, and any risky privileges. */
function grantBadge(r) {
  const tag = (iconName, text, variant) => el('wa-tag', { size: 's', appearance: 'outlined', variant }, icon(iconName), text);
  const tags = [];
  if (r.refused) tags.push(tag('ban', 'refused: account can write', 'danger'));
  else if (r.writePrivileges.length === 0) tags.push(tag('lock', 'grants: read only', 'success'));
  else tags.push(tag('pen', 'grants: can write', F('access').value === 'read-only' ? 'warning' : 'neutral'));
  if (r.riskyPrivileges.length) tags.push(tag('triangle-exclamation', 'risky: ' + r.riskyPrivileges.join(', '), 'warning'));
  return el('div', { class: 'grant-badges' }, ...tags);
}

function fillSchemas(schemas) {
  const current = new Set(selectedSchemas());
  wiz.schemas = schemas.slice();
  $('#schema-checks').replaceChildren(...schemas.map(s => {
    const box = el('wa-checkbox', { value: s, checked: current.has(s), 'aria-label': s });
    const tr = el('tr', { 'data-name': s.toLowerCase() }, el('td', { class: 'check-col' }, box), el('td', { class: 'mono', text: s }));
    tr.addEventListener('click', ev => { if (ev.target === tr || ev.target.tagName === 'TD') { box.checked = !box.checked; syncSchemaAll(); } });
    box.addEventListener('change', syncSchemaAll);
    return tr;
  }));
  F('schemasExtra').value = tags('schemasExtra').filter(s => !schemas.includes(s));
  $('#schema-pick').hidden = schemas.length === 0;
  $('#schemas-hint').hidden = schemas.length > 0;
  $('#schema-filter').value = '';
  syncSchemaAll();
}

function syncSchemaAll() {
  const boxes = $$('#schema-checks wa-checkbox');
  const on = boxes.filter(b => b.checked).length;
  $('#schema-all').checked = on > 0 && on === boxes.length;
  $('#schema-all').indeterminate = on > 0 && on < boxes.length;
}

function renderSummary() {
  const c = connectionFromForm();
  const s = secretFromForm();
  const rows = [];
  const add = (k, v, mono) => rows.push(el('dt', { text: k }), el('dd', { class: mono ? 'mono' : null, text: v }));
  add('Name', c.name, true);
  if (c.description) add('Description', c.description);
  const tls = c.sslMode === 'PREFERRED' ? '' : ' (TLS ' + c.sslMode.toLowerCase().replace('_', ' ') + ')';
  if (c.tunnel) add('Tunnel', c.tunnel + tls, true); else add('Server', c.host + ':' + c.port + tls, true);
  add('User', c.user, true);
  const where = {
    file: 'saved on this computer, readable only by you',
    env: 'environment variable ' + s.envName,
    keep: wiz.existing ? passwordText(wiz.existing.password) : '',
    none: 'no password',
  }[s.mode];
  add('Password', (s.password && s.mode === 'file' ? 'new, ' : '') + where);
  add('Database', c.database || '(whole server)');
  const pg = c.type === 'postgres';
  add(pg ? 'Schemas allowed' : 'Databases allowed', c.schemas.length ? c.schemas.join(', ') : 'all the account can see');
  if (pg) add('Names without a schema', 'looked up in ' + (c.schemas[0] || 'public'));
  const extras = [];
  if (c.allowDrop) extras.push('DROP/TRUNCATE');
  if (c.allowCall) extras.push('CALL');
  if (grantCheckOn(c)) extras.push('refuses accounts that can write');
  if (c.access !== 'read-only') extras.push(c.confirmChanges ? 'asks you before each change' : 'changes run without asking you');
  add('Access', accessLabel(c.access) + (extras.length ? ' · ' + extras.join(', ') : ''));
  if (c.denyTableData.length) add('Rows blocked', c.denyTableData.join(', '), true);
  add('Masked columns', c.maskColumns.length ? c.maskColumns.join(', ') : c.privacyReviewed ? 'none' : 'none (ask your agent for a privacy review)');
  $('#summary').replaceChildren(...rows);
  $('#summary-config').textContent = state.configPath;
}

async function saveWizard() {
  const btn = $('#save-btn');
  wizardError('');
  const c = connectionFromForm();
  const body = { connection: c, secret: secretFromForm(), original: wiz.original };
  if (wiz.proposal && wiz.proposal.needsConfirmation && !$('#proposal-confirm').checked) {
    wizardError('Tick the box to confirm the highlighted changes first.');
    $('#proposal-box').scrollIntoView({ block: 'nearest' });
    return;
  }
  if (wiz.proposal) {
    body.proposal = wiz.proposal.id;
    body.confirmEscalation = $('#proposal-confirm').checked;
  }
  btn.loading = true;
  try {
    const answered = wiz.proposal && wiz.proposal.id === openedFor;
    const r = await api('PUT', '/api/connections/' + encodeURIComponent(c.name), body);
    if (wiz.original && wiz.original !== c.name) tested.delete(wiz.original);
    closeWizard();
    savedMessage('Saved ' + c.name + '.', r);
    await refresh();
    if (answered && !Object.keys((r && r.problems) || {}).length) closeSoon();
  } catch (e) {
    if (!(e instanceof SignedOut)) wizardError(e.message);
  } finally {
    btn.loading = false;
  }
}

function closeWizard() {
  F('password').value = '';
  $('#wizard').open = false;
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
  await refresh().catch(() => {});
  if (answered) closeSoon();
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

// ------------------------------------------------------------------ approving a change

const ENDED = {
  approved: ['success', 'circle-check', 'Approved. The agent runs it now.'],
  rejected: ['warning', 'xmark', 'Rejected. The agent was told not to run it.'],
  expired: ['warning', 'triangle-exclamation', 'Nobody answered in time, so it did not run. The agent was told.'],
  withdrawn: ['warning', 'triangle-exclamation', 'The agent stopped waiting for this change, so it will not run.'],
  dismissed: ['warning', 'triangle-exclamation', 'The window was closed before anyone answered, so it did not run. The agent was told.'],
};

async function showChange(id) {
  stopChangeTimers();
  changeView.id = id;
  $('#nav-change').hidden = false;
  showView('change');
  let d;
  try {
    d = await api('GET', '/api/changes/' + encodeURIComponent(id));
  } catch (e) {
    if (e instanceof SignedOut) return;
    changeEnded(null, e.message);
    return;
  }
  renderChange(d);
}

function renderChange(d) {
  changeView.data = d;
  $('#change-answer').hidden = d.status !== 'waiting';
  $('#change-timer-box').hidden = d.status !== 'waiting';
  $('#change-sql').code = d.sql || '';
  const type = String(d.statementType || '').toUpperCase();
  $('#change-type').textContent = type;
  $('#change-type').setAttribute('variant', /^(DELETE|DROP|TRUNCATE|ALTER)/.test(type) ? 'danger' : 'warning');
  $('#change-conn').textContent = 'on ' + d.connection;
  if (d.status !== 'waiting') {
    changeEnded(d.status);
    return;
  }
  $('#change-result').hidden = true;
  const longRead = d.runSeconds > 0;
  $('#change-title').textContent = longRead ? 'Let a slow query run longer?' : 'Approve a change';
  $('#change-sub').textContent = longRead
    ? 'Your agent’s query on connection “' + d.connection + '” hit the time limit. It reads only, but a long query keeps the database busy.'
    : 'Your agent wants to run this ' + d.statementType + ' on connection “' + d.connection + '”. It runs only if you say so.';
  const n = d.affectedRows;
  const p = d.preview;
  const kind = p && p.kind;
  const [did, does] = kind === 'delete' ? ['deleted', 'deletes'] : kind === 'insert' ? ['added', 'adds'] : ['changed', 'changes'];
  $('#change-count').textContent = longRead ? 'If you approve, it runs once more, for up to ' + d.runSeconds + ' seconds.'
    : n < 0 ? 'It runs only if you approve.' : 'A trial run ' + did + ' ' + n + (n === 1 ? ' row' : ' rows')
    + ' and was rolled back. If you approve, it runs for real, and only if it still ' + does + ' exactly ' + n + '.';
  $('#change-warning').setAttribute('variant', longRead ? 'warning' : 'danger');
  $('#change-warning').hidden = !d.warning;
  $('#change-warning-text').textContent = d.warning || '';
  renderStats(d);
  $('#change-details-card').hidden = !(!p && d.previewText);
  $('#change-details').textContent = (!p && d.previewText) || '';
  renderDiff();
  $('#change-note').hidden = !(p && p.note);
  $('#change-note').textContent = (p && p.note) || '';
  $('#change-message').value = '';
  for (const b of [$('#change-approve'), $('#change-reject')]) b.disabled = false;
  changeView.total = Math.max(1, d.secondsLeft);
  changeView.deadline = Date.now() + d.secondsLeft * 1000;
  tickChange();
  changeView.timer = setInterval(tickChange, 1000);
  changeView.poll = setInterval(pollChange, 3000);
}

function renderStats(d) {
  const p = d.preview;
  const stat = (label, value, note, mono) => el('div', { class: 'stat' },
    el('span', { text: label }), el('strong', { class: mono ? 'mono' : null, text: value }), note ? el('small', { text: note }) : null);
  const out = [];
  if (d.affectedRows >= 0) {
    const verb = p && p.kind === 'delete' ? 'Rows deleted' : p && p.kind === 'insert' ? 'Rows added' : 'Rows changed';
    out.push(stat(verb, String(d.affectedRows), 'trial run, rolled back'));
  }
  if (p && p.kind !== 'delete' && p.kind !== 'insert' && (p.rows || []).length) {
    const keys = new Set(p.keyColumns || []);
    const changed = p.columns.filter((c, i) => !keys.has(c) && p.rows.some(r => r.before && r.after && !same(r.before[i], r.after[i])));
    out.push(stat('Columns changed', String(changed.length), changed.join(', ')));
  }
  if (d.runSeconds > 0) out.push(stat('Longest run', d.runSeconds + ' s', 'if you approve'));
  out.push(stat('Connection', d.connection, d.statementType, true));
  $('#change-stats').replaceChildren(...out);
}

/** The rows as a table: inline shows old → new in each changed cell; split shows each row before and after. */
function renderDiff() {
  const d = changeView.data;
  const p = d && d.preview;
  const table = $('#change-table');
  const rows = (p && p.rows) || [];
  $('#change-diff').hidden = !rows.length;
  table.replaceChildren();
  if (!rows.length) return;
  const keys = new Set(p.keyColumns || []);
  const both = rows.some(r => r.before && r.after);
  $('#diff-mode').hidden = !both;
  const split = both && $('#diff-mode').value === 'split';
  $('#change-more').textContent = p.notShown > 0 ? '… and ' + p.notShown + ' more ' + (p.notShown === 1 ? 'row' : 'rows') + ' not shown.' : '';
  const head = el('tr', {}, split ? el('th', { text: '' }) : null, p.columns.map(c => el('th', { class: keys.has(c) ? 'key' : null, text: c })));
  const body = el('tbody');
  for (const r of rows) {
    if (split && r.before && r.after) {
      for (const side of ['before', 'after']) {
        body.append(el('tr', { class: 'srow ' + side }, el('td', { class: 'sign', text: side === 'before' ? '−' : '+' }),
          p.columns.map((c, i) => el('td', { class: (keys.has(c) ? 'key ' : '') + (!keys.has(c) && !same(r.before[i], r.after[i]) ? 'hl' : '') },
            value(r[side][i])))));
      }
      continue;
    }
    const tr = el('tr', { class: p.kind === 'delete' ? 'removed' : p.kind === 'insert' ? 'added' : null },
      split ? el('td', { class: 'sign', text: p.kind === 'delete' ? '−' : '+' }) : null);
    p.columns.forEach((c, i) => {
      const before = r.before ? r.before[i] : undefined;
      const after = r.after ? r.after[i] : undefined;
      const changed = r.before && r.after && !keys.has(c) && !same(before, after);
      const td = el('td', { class: (keys.has(c) ? 'key ' : '') + (changed ? 'changed' : '') });
      if (changed) td.append(value(before, 'old'), el('span', { class: 'arrow', text: '→' }), value(after, 'new'));
      else td.append(value(r.before ? before : after));
      tr.append(td);
    });
    body.append(tr);
  }
  table.append(el('thead', {}, head), body);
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

function tickChange() {
  const left = Math.max(0, Math.round((changeView.deadline - Date.now()) / 1000));
  $('#change-timer').textContent = Math.floor(left / 60) + ':' + String(left % 60).padStart(2, '0');
  // CSSOM, not a style attribute: the CSP forbids those.
  $('#change-bar').style.width = Math.round(100 * left / changeView.total) + '%';
}

async function pollChange() {
  if (!changeView.id) return;
  try {
    const d = await api('GET', '/api/changes/' + encodeURIComponent(changeView.id));
    if (d.status !== 'waiting') changeEnded(d.status);
  } catch (e) {
    if (!(e instanceof SignedOut)) changeEnded(null, e.message);
  }
}

function stopChangeTimers() {
  clearInterval(changeView.timer);
  clearInterval(changeView.poll);
  changeView.timer = changeView.poll = null;
}

function changeEnded(status, message) {
  stopChangeTimers();
  $('#change-answer').hidden = true;
  $('#change-timer-box').hidden = true;
  const [variant, iconName, text] = ENDED[status] || ['danger', 'circle-xmark', message || 'This change is no longer waiting.'];
  const r = $('#change-result');
  r.setAttribute('variant', variant);
  $('#change-result-icon').name = iconName;
  $('#change-result-text').textContent = text;
  r.hidden = false;
  if (state) {
    state.change = null;
    $('#change-banner').hidden = true;
  }
  if ((status === 'approved' || status === 'rejected') && changeView.id === openedForChange) {
    openedForChange = null;
    setTimeout(() => window.close(), 1800);
  }
}

async function answerChange(approve) {
  const id = changeView.id;
  const btn = approve ? $('#change-approve') : $('#change-reject');
  for (const b of [$('#change-approve'), $('#change-reject')]) b.disabled = true;
  btn.loading = true;
  try {
    const r = await api('POST', '/api/changes/' + encodeURIComponent(id) + (approve ? '/approve' : '/reject'),
      { note: String($('#change-message').value || '') });
    changeEnded(r.status);
  } catch (e) {
    if (e instanceof SignedOut) return;
    for (const b of [$('#change-approve'), $('#change-reject')]) b.disabled = false;
    if (/no longer waiting/.test(e.message)) changeEnded(null, e.message);
    else toast(e.message, 'err');
  } finally {
    btn.loading = false;
  }
}

// ------------------------------------------------------------------ events

/** Applies or undoes the edits made outside the page. */
async function answerEdits(action) {
  if (!state.unconfirmed) return;
  const buttons = [$('#edited-apply-btn'), $('#edited-undo-btn')];
  for (const b of buttons) b.disabled = true;
  try {
    const res = await api('POST', '/api/config/' + action, { id: state.unconfirmed.id });
    const problems = Object.entries(res.problems || {});
    if (action === 'confirm') {
      toast(problems.length ? 'Applied. ' + problems.map(([k, v]) => k + ': ' + v).join('; ') : 'Applied.', problems.length ? 'err' : 'ok');
    } else {
      toast('Undone. config.yaml is back to what you last saved here.', 'ok');
    }
    $('#edited-dialog').open = false;
  } catch (e) {
    if (!(e instanceof SignedOut)) toast(e.message, 'err');
  } finally {
    for (const b of buttons) b.disabled = false;
    await refresh();
  }
}

function wire() {
  for (const a of $$('#nav a')) {
    a.addEventListener('click', ev => {
      ev.preventDefault();
      if (a.dataset.view === 'change') {
        if (state && state.change) showChange(state.change.id); else showView('change');
      } else {
        showView(a.dataset.view);
      }
    });
  }
  $('#add-btn').addEventListener('click', () => openWizard(null));
  $('#empty-add-btn').addEventListener('click', () => openWizard(null));
  $('#filter').addEventListener('input', renderRows);
  $('#filter').addEventListener('wa-clear', renderRows);
  $('#access-filter').addEventListener('change', renderRows);

  $('#close-btn').addEventListener('click', async () => {
    closing = true;
    try { await api('POST', '/api/shutdown', {}); } catch { /* already stopped */ }
    storageSet(TOKEN_KEY, null);
    showView('stopped');
    window.close();
  });

  $('#settings-save').addEventListener('click', saveSettings);

  // The drawer
  $('#drawer').addEventListener('wa-after-hide', ev => { if (ev.target === $('#drawer')) drawerConn = null; });
  const drawerSaved = () => state.connections.find(c => c.name === drawerConn);
  $('#d-test-btn').addEventListener('click', () => { const c = drawerSaved(); if (c) testSaved(c); });
  $('#d-edit').addEventListener('click', () => { const c = drawerSaved(); if (c) openWizard(c); });
  $('#d-delete').addEventListener('click', () => { const c = drawerSaved(); if (c) deleteConnection(c); });

  // The wizard
  F('storage').addEventListener('change', updateStorageRows);
  F('access').addEventListener('change', updateAccessRows);
  F('reach').addEventListener('change', () => { updateTunnelRows(); refreshPasswordStep(); });
  F('type').addEventListener('change', () => { updateTypeRows(); refreshPasswordStep(); });
  for (const n of ['host', 'port', 'user', 'tunnel']) F(n).addEventListener('change', refreshPasswordStep);
  F('password').addEventListener('input', () => {
    // A new password typed while "keep" is selected would be ignored on save; move to secure storage.
    if (F('storage').value === 'keep' && fval('password') && wiz.existing && wiz.existing.password.kind === 'plain') {
      F('storage').value = 'file';
      updateStorageRows();
    }
  });
  $('#test-btn').addEventListener('click', testConnection);
  $('#back-btn').addEventListener('click', () => showStep(Math.max(0, wiz.step - 1)));
  $('#next-btn').addEventListener('click', () => {
    wizardError('');
    if (validateStep(wiz.step)) showStep(Math.min(STEP_NAMES.length - 1, wiz.step + 1));
  });
  $('#save-btn').addEventListener('click', saveWizard);
  $('#reject-btn').addEventListener('click', rejectProposal);
  $('#wizard-cancel').addEventListener('click', closeWizard);
  // Esc or the close button: never keep a typed password around.
  $('#wizard').addEventListener('wa-hide', ev => { if (ev.target === $('#wizard')) F('password').value = ''; });
  $('#stepper').addEventListener('wa-before-step-change', ev => {
    ev.preventDefault();
    const target = STEP_NAMES.indexOf(ev.detail.name);
    if (target < 0 || target === wiz.step) return;
    if (target < wiz.step) { showStep(target); return; }
    for (let i = wiz.step; i < target; i++) {
      if (!validateStep(i)) { showStep(i); return; }
    }
    showStep(target);
  });
  $('#schema-filter').addEventListener('input', filterSchemas);
  $('#schema-filter').addEventListener('wa-clear', filterSchemas);
  $('#schema-all').addEventListener('change', () => {
    const on = $('#schema-all').checked;
    for (const tr of $$('#schema-checks tr')) if (!tr.hidden) $('wa-checkbox', tr).checked = on;
    syncSchemaAll();
  });

  // Banners
  $('#proposal-review-btn').addEventListener('click', () => { if (state.proposal) reviewProposal(state.proposal); });
  $('#change-review-btn').addEventListener('click', () => { if (state.change) showChange(state.change.id); });
  $('#edited-review-btn').addEventListener('click', () => { $('#edited-dialog').open = true; });
  $('#edited-later-btn').addEventListener('click', () => { $('#edited-dialog').open = false; });
  $('#edited-apply-btn').addEventListener('click', () => answerEdits('confirm'));
  $('#edited-undo-btn').addEventListener('click', () => answerEdits('undo'));

  // Approving a change
  $('#change-approve').addEventListener('click', () => answerChange(true));
  $('#change-reject').addEventListener('click', () => answerChange(false));
  $('#diff-mode').addEventListener('change', renderDiff);
}

function filterSchemas() {
  const q = String($('#schema-filter').value || '').trim().toLowerCase();
  for (const tr of $$('#schema-checks tr')) tr.hidden = !!q && !tr.dataset.name.includes(q);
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
  } catch (e) {
    if (!(e instanceof SignedOut)) {
      showView('signedout');
      $('#signedout-text').textContent = e.message;
    }
  }
}

start();
