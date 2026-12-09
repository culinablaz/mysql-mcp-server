'use strict';

// Setup UI for mysql-mcp-server. Plain DOM, no libraries, no inline code (the page's CSP forbids it),
// and text is only ever set with textContent, so nothing from the config can become markup.
(() => {
  const $ = (sel, root = document) => root.querySelector(sel);
  const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));
  const TOKEN_KEY = 'mysql-mcp-setup-token';
  const STEPS = 4;
  const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;

  let token = null;
  let state = null;
  let view = 'connections';
  let openedFor = null; // the proposal this tab was opened to review
  let openedForChange = null; // the change this window was opened to approve
  const changeView = { id: null, timer: null, poll: null, deadline: 0 };
  const wiz = { step: 0, original: null, existing: null, tested: null, proposal: null };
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
    description: 'Description', host: 'Host', port: 'Port', tunnel: 'Tunnel command', user: 'User', database: 'Default database',
    access: 'Access', schemas: 'Databases allowed', sslMode: 'Encryption (TLS)', allowPublicKeyRetrieval: 'Public key retrieval',
    denyTableData: 'Tables whose rows are blocked', maskColumns: 'Masked columns',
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

  function lines(text) {
    return (text || '').split('\n').map(s => s.trim()).filter(Boolean);
  }

  function accessLabel(access) {
    return { 'read-only': 'Read only', 'read-write': 'Read & write', ddl: 'Read, write & DDL' }[access] || access;
  }

  function accessClass(access) {
    return { 'read-only': 'ro', 'read-write': 'rw', ddl: 'ddl' }[access] || '';
  }

  function passwordText(p, connName) {
    switch (p.kind) {
      case 'none': return 'none';
      case 'file': return p.managed ? 'saved on this computer' : 'file ' + p.path;
      case 'env': return 'environment variable ' + p.name;
      case 'cmd': return 'from a command';
      case 'plain': return 'plain text in config.yaml';
      default: return 'invalid reference';
    }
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
      throw new Error('The setup page is not running any more. Ask your agent to open it again, or run --ui.');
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

  function showView(name) {
    for (const v of $$('.view')) v.hidden = v.id !== 'view-' + name;
    const signedIn = ['connections', 'editor', 'settings'].includes(name);
    $('#tabs').hidden = !signedIn;
    $('#close-btn').hidden = !signedIn;
    if (signedIn) {
      view = name;
      for (const t of $$('.tab')) t.classList.toggle('active', t.dataset.view === name);
    }
  }

  function render() {
    renderConnections();
    renderEditor();
    renderSettings();
  }

  function renderConnections() {
    const banners = $('#banners');
    banners.replaceChildren();
    if (state.loadError) {
      banners.append(el('div', { class: 'banner err', text: state.loadError + ' The UI will not change the file until it is fixed.' }));
    }
    for (const w of state.warnings || []) {
      if (/password is plain text/.test(w)) continue;
      banners.append(el('div', { class: 'banner warn', text: w }));
    }
    const plain = state.connections.filter(c => c.password.kind === 'plain').map(c => c.name);
    if (plain.length) {
      banners.append(el('div', {
        class: 'banner warn',
        text: (plain.length === 1 ? 'Connection ' : 'Connections ') + plain.join(', ') + (plain.length === 1 ? ' has its' : ' have their')
          + ' password in config.yaml as plain text. Edit ' + (plain.length === 1 ? 'it' : 'them')
          + ' and choose "Save it on this computer" to move the password into its own file.',
      }));
    }

    renderEdited();

    const cb = $('#change-banner');
    cb.hidden = !state.change;
    if (state.change) {
      $('#change-banner-text').textContent = 'Your agent is waiting for your approval of a ' + state.change.statementType
        + ' on “' + state.change.connection + '”.';
    }

    const pb = $('#proposal-banner');
    pb.hidden = !state.proposal;
    if (state.proposal) {
      $('#proposal-banner-text').textContent = state.proposal.edit
        ? 'Your agent proposes changes to “' + state.proposal.name + '”.'
        : 'Your agent proposes a new connection, “' + state.proposal.name + '”.';
    }

    const cards = $('#cards');
    cards.replaceChildren();
    $('#empty').hidden = state.connections.length > 0;
    $('#add-btn').hidden = state.connections.length === 0;
    for (const c of state.connections) cards.append(card(c));
    $('#setup-command').textContent = state.client.setupCommand;
    $('#config-path').textContent = 'Config file: ' + state.configPath + (state.configExists ? '' : ' (created on first save)');
  }

  /** The banner for changes made to config.yaml outside the page that wait for the user. */
  function renderEdited() {
    $('#edited-banner').hidden = !state.unconfirmed;
    if (state.unconfirmed) {
      $('#edited-list').replaceChildren(...state.unconfirmed.changes.map(c => el('li', { text: c })));
      $('#edited-undo-btn').hidden = !state.unconfirmed.canUndo;
    }
  }

  function card(c) {
    const status = el('div', { class: 'card-status', hidden: true });
    const meta = el('dl', { class: 'card-meta' });
    const add = (k, v) => meta.append(el('dt', { text: k }), el('dd', { text: v }));
    if (c.tunnel) add('Tunnel', c.tunnel); else add('Server', c.host + ':' + (c.port || 3306));
    add('User', c.user || '');
    add('Database', c.database || '(whole server)');
    if (c.schemas && c.schemas.length) add('Limited to', c.schemas.join(', '));
    add('Password', passwordText(c.password, c.name));

    const testBtn = el('button', { class: 'btn small', type: 'button', text: 'Test' });
    testBtn.addEventListener('click', async () => {
      testBtn.disabled = true;
      status.hidden = false;
      status.className = 'card-status';
      status.textContent = 'Connecting…';
      try {
        const r = await api('POST', '/api/test', {
          connection: connectionFromSaved(c), secret: { mode: 'keep' }, original: c.name,
        });
        status.className = 'card-status ' + (r.ok ? 'ok' : 'err');
        status.textContent = r.ok ? '✓ ' + r.product + ' ' + r.version + '. ' + r.advice : '✕ ' + r.error;
        if (!r.ok) appendTunnelOutput(status, r.tunnelOutput);
      } catch (e) {
        if (e instanceof SignedOut) return;
        status.className = 'card-status err';
        status.textContent = '✕ ' + e.message;
      } finally {
        testBtn.disabled = false;
      }
    });
    const editBtn = el('button', { class: 'btn small', type: 'button', text: 'Edit', onclick: () => openWizard(c) });
    const delBtn = el('button', { class: 'btn small danger', type: 'button', text: 'Delete' });
    delBtn.addEventListener('click', async () => {
      const extra = c.password.managed ? ' Its saved password is removed too.' : '';
      if (!confirm('Delete the connection "' + c.name + '"?' + extra)) return;
      try {
        const r = await api('DELETE', '/api/connections/' + encodeURIComponent(c.name));
        savedMessage('Deleted ' + c.name + '.', r);
        await refresh();
      } catch (e) {
        if (!(e instanceof SignedOut)) toast(e.message, 'err');
      }
    });

    return el('article', { class: 'card' },
      el('div', { class: 'card-head' },
        el('div', { class: 'card-title', text: c.name }),
        el('span', { class: 'badge ' + accessClass(c.access), text: accessLabel(c.access) })),
      el('div', { class: 'card-desc', text: c.description || '' }),
      meta,
      status,
      el('div', { class: 'card-actions' }, testBtn, editBtn, el('div', { class: 'spacer' }), delBtn));
  }

  const EDITOR_STATES = {
    added: 'Added',
    outdated: 'Added, but for another jar or config: update it',
    other: 'Has a different server called “mysql”',
  };

  function renderEditor() {
    const cl = state.client;
    $('#editor-command').textContent = cl.command;
    const list = $('#editor-list');
    list.replaceChildren();
    if (!cl.fromJar) {
      list.append(el('p', { class: 'hint', text: 'Run the server from its jar to add it to an editor.' }));
    }
    // Tools found on this computer first.
    const rows = cl.clients.slice().sort((a, b) => Number(b.found || b.state !== 'none') - Number(a.found || a.state !== 'none'));
    for (const c of rows) list.append(editorRow(c, cl.fromJar));
  }

  function editorRow(c, fromJar) {
    const present = c.found || c.state !== 'none';
    const status = c.state !== 'none' ? EDITOR_STATES[c.state] : present ? 'Not added' : 'Not found on this computer';
    const manual = el('div', { class: 'editor-manual', hidden: true },
      el('p', { class: 'muted small', text: c.id === 'claude-code' ? 'Run this in a terminal:' : 'Add this to ' + c.where + ':' }),
      el('pre', { class: 'code select-all', text: c.manual }));
    const show = el('button', { class: 'btn small ghost', type: 'button', text: 'Show setup' });
    show.addEventListener('click', () => {
      manual.hidden = !manual.hidden;
      show.textContent = manual.hidden ? 'Show setup' : 'Hide setup';
    });
    const actions = el('div', { class: 'editor-actions' }, show);
    let allow = null;
    if (c.id === 'claude-code' && c.state !== 'added' && !c.cannotAdd) {
      allow = el('label', { class: 'check small-check' }, el('input', { type: 'checkbox', checked: true }),
        'Let Claude Code run the read tools without asking, and keep its file tools out of the password folder');
    }
    if (fromJar && !c.cannotAdd && c.state !== 'added') {
      const label = c.state === 'outdated' ? 'Update' : c.state === 'other' ? 'Replace' : 'Add';
      const add = el('button', { class: 'btn small' + (present ? ' primary' : ''), type: 'button', text: label });
      add.addEventListener('click', () => editorAction(c, 'add', add, {
        replace: c.state === 'other', allowReadTools: allow ? allow.querySelector('input').checked : true,
      }));
      actions.append(add);
    }
    if (fromJar && (c.state === 'added' || c.state === 'outdated')) {
      const drop = el('button', { class: 'btn small danger', type: 'button', text: 'Remove' });
      drop.addEventListener('click', () => editorAction(c, 'remove', drop, {}));
      actions.append(drop);
    }
    return el('div', { class: 'editor-row' + (present ? '' : ' absent') },
      el('div', { class: 'editor-main' },
        el('div', { class: 'editor-name', text: c.label }),
        el('div', { class: 'editor-status' + (c.state === 'added' ? ' good' : ''), text: status })),
      actions,
      allow,
      c.cannotAdd ? el('p', { class: 'hint editor-note', text: c.cannotAdd }) : null,
      manual);
  }

  async function editorAction(c, action, btn, extra) {
    if (action === 'add' && c.state === 'other'
        && !confirm('Replace the other “mysql” server in ' + c.label + ' with this one?')) return;
    btn.disabled = true;
    try {
      state.client = await api('POST', '/api/editors/' + encodeURIComponent(c.id), Object.assign({ action }, extra));
      renderEditor();
      toast(action === 'add' ? 'Added to ' + c.label + '. Restart it, or reload its MCP servers.' : 'Removed from ' + c.label + '.');
    } catch (e) {
      if (!(e instanceof SignedOut)) toast(e.message, 'err');
    } finally {
      btn.disabled = false;
    }
  }

  function renderSettings() {
    const f = $('#settings-form');
    for (const [k, v] of Object.entries(state.defaults)) {
      if (f.elements[k]) f.elements[k].value = v;
    }
    f.elements.auditEnabled.checked = !!state.audit.enabled;
    f.elements.logSql.checked = !!state.audit.logSql;
    f.elements.auditFile.value = state.audit.file || '';
    f.elements.agentProposals.checked = !!state.agentProposals;
  }

  // ------------------------------------------------------------------ wizard

  const form = () => $('#wizard-form');

  function connectionFromSaved(c) {
    return {
      name: c.name, description: c.description, host: c.host, port: c.port, tunnel: c.tunnel, database: c.database, user: c.user,
      access: c.access, allowDrop: c.allowDrop, allowCall: c.allowCall, confirmChanges: c.confirmChanges, sslMode: c.sslMode,
      allowPublicKeyRetrieval: c.allowPublicKeyRetrieval, requireReadOnlyGrants: c.requireReadOnlyGrants,
      schemas: c.schemas, denyTableData: c.denyTableData, maskColumns: c.maskColumns, limits: c.limits,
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
    $('#proposal-confirm-row').hidden = !(p && p.needsConfirmation);
    $('#proposal-confirm').checked = false;
    if (!p) return;
    $('#proposal-title').textContent = p.edit
      ? 'Your agent proposes changes to “' + p.name + '”. Nothing is saved until you save.'
      : 'Your agent proposes this connection. Nothing is saved until you save.';
    $('#proposal-reason').textContent = p.reason;
    const list = $('#proposal-changes');
    list.replaceChildren();
    for (const ch of p.changes) {
      const show = v => (v === null || v === undefined || v === '' ? '(none)'
        : Array.isArray(v) ? (v.length ? v.join(', ') : ch.field === 'schemas' ? '(all)' : '(none)') : String(v));
      const item = el('li', { class: ch.flag ? 'flag-' + ch.flag : '' },
        el('b', { text: (FIELD_LABELS[ch.field] || ch.field) + ': ' }),
        p.edit ? show(ch.from) + ' → ' : '',
        el('span', { class: 'to', text: show(ch.to) }));
      if (ch.flag === 'escalation') item.append(el('small', { text: ESCALATION_NOTES[ch.field] || 'Gives the agent more than before.' }));
      if (ch.flag === 'address') item.append(el('small', { text: 'A different server or account: you will type the password again.' }));
      if (ch.flag === 'command') item.append(el('small', { text: COMMAND_NOTE + (p.edit ? ' You will type the password again.' : '') }));
      list.append(item);
    }
  }

  function openWizard(existing, proposal) {
    const f = form();
    f.reset();
    wiz.step = 0;
    wiz.original = existing ? existing.name : null;
    wiz.existing = existing || null;
    wiz.tested = null;
    wiz.proposal = proposal || null;
    renderProposal(wiz.proposal);
    $('#wizard-title').textContent = proposal ? 'Review proposal' : existing ? 'Edit ' + existing.name : 'Add connection';
    $('#test-result').hidden = true;
    $('#wizard-error').hidden = true;
    $('#schema-checks').replaceChildren();
    $('#schema-list').replaceChildren();
    $('#schemas-hint').hidden = false;

    const c = proposal ? proposal.connection : existing || {};
    f.elements.name.value = c.name || '';
    f.elements.description.value = c.description || '';
    f.elements.host.value = c.host || '';
    f.elements.port.value = c.port || 3306;
    f.elements.useTunnel.checked = !!c.tunnel;
    f.elements.tunnel.value = c.tunnel || '';
    updateTunnelRows();
    f.elements.sslMode.value = (c.sslMode || 'PREFERRED').toUpperCase();
    f.elements.allowPublicKeyRetrieval.checked = !!c.allowPublicKeyRetrieval;
    f.elements.user.value = c.user || '';
    f.elements.password.value = '';
    f.elements.database.value = c.database || '';
    f.elements.schemasExtra.value = (c.schemas || []).join('\n');
    f.elements.access.value = c.access || 'read-only';
    f.elements.requireReadOnlyGrants.checked = !!c.requireReadOnlyGrants;
    f.elements.allowDrop.checked = !!c.allowDrop;
    f.elements.allowCall.checked = !!c.allowCall;
    f.elements.confirmChanges.checked = c.confirmChanges !== false;
    f.elements.denyTableData.value = (c.denyTableData || []).join('\n');
    f.elements.maskColumns.value = (c.maskColumns || []).join('\n');
    const limits = c.limits || {};
    for (const k of ['maxRows', 'queryTimeoutSeconds', 'maxAffectedRows']) {
      f.elements['limit_' + k].value = limits[k] !== undefined ? limits[k] : '';
    }

    setupStorage(existing);
    $('#connect-more').open = f.elements.storage.value !== 'file' || f.elements.sslMode.value !== 'PREFERRED'
      || f.elements.allowPublicKeyRetrieval.checked;
    updateAccessRows();
    showStep(0);
    $('#wizard').showModal();
    f.elements.name.focus();
  }

  /** Whether host, port or user differ from the saved connection: then its password is not reused. */
  function addressChanged() {
    const e = wiz.existing;
    if (!e) return false;
    const f = form();
    const tunnel = f.elements.useTunnel.checked ? f.elements.tunnel.value.trim() : '';
    if (tunnel !== String(e.tunnel || '').trim()) return true;
    if (tunnel) return f.elements.user.value !== (e.user || '');
    return f.elements.host.value.trim().toLowerCase() !== String(e.host || '').trim().toLowerCase()
      || Number(f.elements.port.value || 3306) !== Number(e.port || 3306)
      || f.elements.user.value !== (e.user || '');
  }

  /** On the password step: when the address changed, the saved password must be typed again. */
  function refreshPasswordStep() {
    const f = form();
    const keep = $('.choice[data-mode="keep"]');
    if (!addressChanged()) {
      if (wiz.addressNote) setupStorage(wiz.existing);
      wiz.addressNote = false;
      return;
    }
    wiz.addressNote = true;
    if (!keep.hidden && f.elements.storage.value === 'keep') f.elements.storage.value = 'file';
    keep.hidden = true;
    if (wiz.proposal && f.elements.storage.value === 'env') f.elements.storage.value = 'file';
    $('#password-hint').textContent = 'The server or user changed, so the saved password is not used for it. Enter the password.';
    updateStorageRows();
  }

  function setupStorage(existing) {
    const f = form();
    const p = existing ? existing.password : null;
    const keep = $('.choice[data-mode="keep"]');
    keep.hidden = true;
    let mode = 'file';
    let hint = '';
    if (p) {
      if (p.kind === 'none') {
        mode = 'none';
      } else if (p.kind === 'file' && p.managed) {
        mode = 'file';
        hint = 'Saved. Leave empty to keep it.';
      } else if (p.kind === 'env') {
        mode = 'env';
        f.elements.envName.value = p.name;
        hint = 'Only used for “Test connection”; the server reads ' + p.name + '.';
      } else {
        mode = 'keep';
        keep.hidden = false;
        $('#keep-detail').textContent = 'Currently: ' + passwordText(p, existing.name) + '.';
        hint = p.kind === 'plain'
          ? 'Choose “Save it on this computer” to move it out of config.yaml; no need to type it again.'
          : 'Type a password only to test, or to save a new one.';
      }
    }
    f.elements.storage.value = mode;
    $('#password-hint').textContent = hint;
    updateStorageRows();
  }

  function updateStorageRows() {
    const f = form();
    const mode = f.elements.storage.value;
    $('#env-name-row').hidden = mode !== 'env';
    f.elements.password.disabled = mode === 'none';
  }

  function updateAccessRows() {
    const f = form();
    const access = f.elements.access.value;
    $('#require-row').hidden = access !== 'read-only';
    $('#drop-row').hidden = access !== 'ddl';
    $('#call-row').hidden = access === 'read-only';
    $('#confirm-row').hidden = access === 'read-only';
    if (access !== 'read-only') f.elements.requireReadOnlyGrants.checked = false;
    if (access !== 'ddl') f.elements.allowDrop.checked = false;
    if (access === 'read-only') f.elements.allowCall.checked = false;
  }

  function showStep(n) {
    wiz.step = n;
    for (const s of $$('#wizard .step')) s.hidden = Number(s.dataset.step) !== n;
    for (const li of $$('#stepper li')) {
      const i = Number(li.dataset.step);
      li.classList.toggle('active', i === n);
      li.classList.toggle('done', i < n);
    }
    $('#back-btn').hidden = n === 0;
    $('#next-btn').hidden = n === STEPS - 1;
    $('#save-btn').hidden = n !== STEPS - 1;
    $('#wizard-error').hidden = true;
    if (n === STEPS - 1) renderSummary();
  }

  function wizardError(message) {
    const box = $('#wizard-error');
    box.textContent = message;
    box.hidden = !message;
  }

  function selectedSchemas() {
    const f = form();
    const picked = $$('#schema-checks input:checked').map(i => i.value);
    const all = [...new Set([...picked, ...lines(f.elements.schemasExtra.value)])];
    const db = f.elements.database.value.trim();
    if (db && all.length && !all.includes(db)) all.unshift(db);
    return all;
  }

  function updateTunnelRows() {
    const on = form().elements.useTunnel.checked;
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
    const f = form();
    const base = wiz.existing ? connectionFromSaved(wiz.existing) : {};
    const limits = Object.assign({}, base.limits || {});
    for (const k of ['maxRows', 'queryTimeoutSeconds', 'maxAffectedRows']) {
      const v = f.elements['limit_' + k].value.trim();
      if (v) limits[k] = Number(v); else delete limits[k];
    }
    return Object.assign(base, {
      name: f.elements.name.value.trim(),
      description: f.elements.description.value.trim(),
      host: f.elements.useTunnel.checked ? '' : f.elements.host.value.trim(),
      port: f.elements.useTunnel.checked ? null : f.elements.port.value ? Number(f.elements.port.value) : 3306,
      tunnel: f.elements.useTunnel.checked ? f.elements.tunnel.value.trim() : '',
      sslMode: f.elements.sslMode.value,
      allowPublicKeyRetrieval: f.elements.allowPublicKeyRetrieval.checked,
      user: f.elements.user.value,
      database: f.elements.database.value.trim(),
      schemas: selectedSchemas(),
      access: f.elements.access.value,
      requireReadOnlyGrants: f.elements.requireReadOnlyGrants.checked,
      allowDrop: f.elements.allowDrop.checked,
      allowCall: f.elements.allowCall.checked,
      confirmChanges: f.elements.confirmChanges.checked,
      denyTableData: lines(f.elements.denyTableData.value),
      maskColumns: lines(f.elements.maskColumns.value),
      limits,
    });
  }

  function secretFromForm() {
    const f = form();
    return {
      mode: f.elements.storage.value,
      password: f.elements.storage.value === 'none' ? '' : f.elements.password.value,
      envName: f.elements.envName.value.trim(),
    };
  }

  function validateStep(n) {
    const f = form();
    const step = $('#wizard .step[data-step="' + n + '"]');
    for (const input of $$('input, select, textarea', step)) {
      if (!input.disabled && !input.closest('[hidden]') && !input.checkValidity()) {
        input.reportValidity();
        return false;
      }
    }
    if (n === 0) {
      const name = f.elements.name.value.trim();
      if (!NAME_RE.test(name)) {
        wizardError('Use letters, digits, - and _ for the name, starting with a letter or digit.');
        return false;
      }
      if (name !== wiz.original && state.connections.some(c => c.name === name)) {
        wizardError('There is already a connection named "' + name + '".');
        return false;
      }
      if (f.elements.useTunnel.checked && !f.elements.tunnel.value.includes('{port}')) {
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
          : 'Enter the password, or choose “No password” under More options.');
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
    btn.disabled = true;
    out.hidden = false;
    out.className = 'result';
    out.textContent = 'Connecting…';
    try {
      const body = { connection: connectionFromForm(), secret: secretFromForm(), original: wiz.original };
      if (proposedCommandUnconfirmed(body.connection)) {
        out.className = 'result err';
        out.textContent = 'Test runs the proposed tunnel command. Read it, then tick the box to confirm the highlighted changes.';
        $('#proposal-box').scrollIntoView({ block: 'nearest' });
        return;
      }
      if (wiz.proposal) body.confirmEscalation = $('#proposal-confirm').checked;
      const r = await api('POST', '/api/test', body);
      out.replaceChildren();
      if (r.ok) {
        const risky = form().elements.access.value === 'read-only' && r.writePrivileges.length > 0;
        out.className = 'result ' + (risky ? 'warn' : 'ok');
        out.append(el('b', { text: '✓ Connected to ' + r.product + ' ' + r.version }), r.advice);
        wiz.tested = r;
        fillSchemas(r.schemas);
      } else {
        out.className = 'result err';
        out.append(el('b', { text: '✕ Could not connect' }), r.error);
        appendTunnelOutput(out, r.tunnelOutput);
      }
    } catch (e) {
      if (e instanceof SignedOut) return;
      out.className = 'result err';
      out.textContent = e.message;
    } finally {
      btn.disabled = false;
    }
  }

  function fillSchemas(schemas) {
    const f = form();
    const current = new Set(selectedSchemas());
    const checks = $('#schema-checks');
    checks.replaceChildren();
    const list = $('#schema-list');
    list.replaceChildren();
    for (const s of schemas) {
      list.append(el('option', { value: s }));
      checks.append(el('label', { class: 'check' },
        el('input', { type: 'checkbox', value: s, checked: current.has(s) }), s));
    }
    const extra = lines(f.elements.schemasExtra.value).filter(s => !schemas.includes(s));
    f.elements.schemasExtra.value = extra.join('\n');
    $('#schemas-hint').hidden = schemas.length > 0;
  }

  function renderSummary() {
    const c = connectionFromForm();
    const s = secretFromForm();
    const dl = $('#summary');
    dl.replaceChildren();
    const add = (k, v) => dl.append(el('dt', { text: k }), el('dd', { text: v }));
    add('Name', c.name);
    if (c.description) add('Description', c.description);
    const tls = c.sslMode === 'PREFERRED' ? '' : ' (TLS ' + c.sslMode.toLowerCase().replace('_', ' ') + ')';
    if (c.tunnel) add('Tunnel', c.tunnel + tls); else add('Server', c.host + ':' + c.port + tls);
    add('User', c.user);
    const where = {
      file: 'saved on this computer, readable only by you',
      env: 'environment variable ' + s.envName,
      keep: wiz.existing ? passwordText(wiz.existing.password, wiz.existing.name) : '',
      none: 'no password',
    }[s.mode];
    add('Password', (s.password && s.mode === 'file' ? 'new, ' : '') + where);
    add('Database', c.database || '(whole server)');
    add('Databases allowed', c.schemas.length ? c.schemas.join(', ') : 'all the account can see');
    const extras = [];
    if (c.allowDrop) extras.push('DROP/TRUNCATE');
    if (c.allowCall) extras.push('CALL');
    if (c.requireReadOnlyGrants) extras.push('refuses accounts that can write');
    if (c.access !== 'read-only') extras.push(c.confirmChanges ? 'asks you before each change' : 'changes run without asking you');
    add('Access', accessLabel(c.access) + (extras.length ? ' · ' + extras.join(', ') : ''));
    if (c.denyTableData.length) add('Rows blocked', c.denyTableData.join(', '));
    add('Masked columns', c.maskColumns.length ? c.maskColumns.join(', ') : 'none (ask your agent for a privacy review)');
    $('#summary-config').textContent = state.configPath;
  }

  async function saveWizard() {
    const btn = $('#save-btn');
    btn.disabled = true;
    wizardError('');
    try {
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
      const answered = wiz.proposal && wiz.proposal.id === openedFor;
      const r = await api('PUT', '/api/connections/' + encodeURIComponent(c.name), body);
      form().elements.password.value = '';
      $('#wizard').close();
      savedMessage('Saved ' + c.name + '.', r);
      await refresh();
      if (answered && !Object.keys((r && r.problems) || {}).length) closeSoon();
    } catch (e) {
      if (!(e instanceof SignedOut)) wizardError(e.message);
    } finally {
      btn.disabled = false;
    }
  }

  function closeWizard() {
    form().elements.password.value = '';
    $('#wizard').close();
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
    approved: ['ok', 'Approved. The agent runs it now.'],
    rejected: ['warn', 'Rejected. The agent was told not to run it.'],
    expired: ['warn', 'Nobody answered in time, so it did not run. The agent was told.'],
    withdrawn: ['warn', 'The agent stopped waiting for this change, so it will not run.'],
  };

  async function showChange(id) {
    stopChangeTimers();
    changeView.id = id;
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
    $('#change-answer').hidden = d.status !== 'waiting';
    if (d.status !== 'waiting') {
      changeEnded(d.status);
      return;
    }
    $('#change-result').hidden = true;
    $('#change-title').textContent = 'Approve a change';
    $('#change-sub').textContent = 'Your agent wants to run this ' + d.statementType + ' on connection “' + d.connection
      + '”. It runs only if you say so.';
    $('#change-sql').textContent = d.sql;
    const n = d.affectedRows;
    const kind = d.preview && d.preview.kind;
    const [did, does] = kind === 'delete' ? ['deleted', 'deletes'] : kind === 'insert' ? ['added', 'adds'] : ['changed', 'changes'];
    $('#change-count').textContent = n < 0 ? '' : 'A trial run ' + did + ' ' + n + (n === 1 ? ' row' : ' rows')
      + ' and was rolled back. If you approve, it runs for real, and only if it still ' + does + ' exactly ' + n + '.';
    $('#change-warning').hidden = !d.warning;
    $('#change-warning').textContent = d.warning || '';
    const p = d.preview;
    $('#change-details').hidden = !(!p && d.previewText);
    $('#change-details').textContent = (!p && d.previewText) || '';
    renderDiff(p);
    $('#change-more').hidden = !(p && p.notShown > 0);
    if (p && p.notShown > 0) $('#change-more').textContent = '… and ' + p.notShown + ' more ' + (p.notShown === 1 ? 'row' : 'rows') + ' not shown.';
    $('#change-note').hidden = !(p && p.note);
    $('#change-note').textContent = (p && p.note) || '';
    $('#change-message').value = '';
    for (const b of [$('#change-approve'), $('#change-reject')]) b.disabled = false;
    changeView.deadline = Date.now() + d.secondsLeft * 1000;
    tickChange();
    changeView.timer = setInterval(tickChange, 1000);
    changeView.poll = setInterval(pollChange, 3000);
  }

  /** The rows as a table: changed cells show old and new value; deleted and added rows are tinted. */
  function renderDiff(p) {
    const table = $('#change-table');
    table.replaceChildren();
    const rows = (p && p.rows) || [];
    $('#change-diff').hidden = !rows.length;
    if (!rows.length) return;
    const keys = new Set(p.keyColumns || []);
    table.append(el('thead', {}, el('tr', {}, p.columns.map(c => el('th', { class: keys.has(c) ? 'key' : null, text: c })))));
    const body = el('tbody');
    for (const r of rows) {
      const tr = el('tr', { class: p.kind === 'delete' ? 'removed' : p.kind === 'insert' ? 'added' : null });
      p.columns.forEach((c, i) => {
        const before = r.before ? r.before[i] : undefined;
        const after = r.after ? r.after[i] : undefined;
        const td = el('td', { class: keys.has(c) ? 'key' : null });
        if (r.before && r.after && !keys.has(c) && !same(before, after)) {
          td.append(value(before, 'old'), el('span', { class: 'arrow', text: '→' }), value(after, 'new'));
        } else {
          td.append(value(r.before ? before : after));
        }
        tr.append(td);
      });
      body.append(tr);
    }
    table.append(body);
  }

  function same(a, b) {
    return a === b || (a !== null && b !== null && String(a) === String(b));
  }

  function value(v, cls) {
    if (v === null || v === undefined) return el('span', { class: 'null' + (cls ? ' ' + cls : ''), text: 'NULL' });
    // Date-times arrive as 2026-12-09T13:00:00; people read them with a space.
    const text = typeof v === 'string' ? v.replace(/^(\d{4}-\d\d-\d\d)T(\d\d:\d\d)/, '$1 $2') : String(v);
    return el('span', { class: cls || null, text: text });
  }

  function tickChange() {
    const left = Math.max(0, Math.round((changeView.deadline - Date.now()) / 1000));
    $('#change-timer').textContent = 'The agent waits ' + Math.floor(left / 60) + ':' + String(left % 60).padStart(2, '0')
      + ' more for your answer.';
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
    const [kind, text] = ENDED[status] || ['err', message || 'This change is no longer waiting.'];
    const r = $('#change-result');
    r.className = 'result ' + kind;
    r.textContent = text;
    r.hidden = false;
    if ((status === 'approved' || status === 'rejected') && changeView.id === openedForChange) {
      openedForChange = null;
      setTimeout(() => window.close(), 1800);
    }
  }

  async function answerChange(approve) {
    const id = changeView.id;
    for (const b of [$('#change-approve'), $('#change-reject')]) b.disabled = true;
    try {
      const r = await api('POST', '/api/changes/' + encodeURIComponent(id) + (approve ? '/approve' : '/reject'),
        { note: $('#change-message').value });
      changeEnded(r.status);
    } catch (e) {
      if (e instanceof SignedOut) return;
      for (const b of [$('#change-approve'), $('#change-reject')]) b.disabled = false;
      if (/no longer waiting/.test(e.message)) changeEnded(null, e.message);
      else toast(e.message, 'err');
    }
  }

  // ------------------------------------------------------------------ events

  function wire() {
    for (const t of $$('.tab')) t.addEventListener('click', () => showView(t.dataset.view));
    $('#add-btn').addEventListener('click', () => openWizard(null));
    $('#empty-add-btn').addEventListener('click', () => openWizard(null));

    $('#close-btn').addEventListener('click', async () => {
      try { await api('POST', '/api/shutdown', {}); } catch { /* already stopped */ }
      storageSet(TOKEN_KEY, null);
      showView('stopped');
      window.close();
    });

    // Esc hides a hover hint without moving the mouse; it comes back on the next hover or focus.
    document.addEventListener('keydown', (ev) => {
      if (ev.key !== 'Escape') return;
      for (const t of $$('.tip')) if (t.matches(':hover, :focus-visible')) t.classList.add('closed');
    });
    for (const t of $$('.tip')) {
      // Not mouseleave: hiding the box itself moves the mouse "out" of it.
      t.addEventListener('mouseenter', () => t.classList.remove('closed'));
      t.addEventListener('focusout', () => t.classList.remove('closed'));
    }

    $('#settings-form').addEventListener('submit', async (ev) => {
      ev.preventDefault();
      const f = ev.target;
      const defaults = {};
      for (const k of Object.keys(state.defaults)) defaults[k] = f.elements[k].value;
      try {
        const r = await api('PUT', '/api/settings', {
          defaults,
          audit: { enabled: f.elements.auditEnabled.checked, logSql: f.elements.logSql.checked, file: f.elements.auditFile.value },
          agentProposals: f.elements.agentProposals.checked,
        });
        savedMessage('Settings saved.', r);
        await refresh();
      } catch (e) {
        if (!(e instanceof SignedOut)) toast(e.message, 'err');
      }
    });

    const f = form();
    for (const r of $$('input[name="storage"]', f)) r.addEventListener('change', updateStorageRows);
    for (const r of $$('input[name="access"]', f)) r.addEventListener('change', updateAccessRows);
    f.elements.useTunnel.addEventListener('change', () => { updateTunnelRows(); refreshPasswordStep(); });
    for (const n of ['host', 'port', 'user', 'tunnel']) f.elements[n].addEventListener('change', refreshPasswordStep);
    f.elements.password.addEventListener('input', () => {
      // A new password typed while "keep" is selected would be ignored on save; move to secure storage.
      if (f.elements.storage.value === 'keep' && f.elements.password.value && wiz.existing
          && wiz.existing.password.kind === 'plain') {
        f.elements.storage.value = 'file';
        updateStorageRows();
      }
    });
    f.addEventListener('submit', ev => ev.preventDefault());
    $('#test-btn').addEventListener('click', testConnection);
    $('#back-btn').addEventListener('click', () => showStep(Math.max(0, wiz.step - 1)));
    $('#next-btn').addEventListener('click', () => {
      wizardError('');
      if (validateStep(wiz.step)) showStep(Math.min(STEPS - 1, wiz.step + 1));
    });
    $('#save-btn').addEventListener('click', saveWizard);
    $('#reject-btn').addEventListener('click', rejectProposal);
    $('#proposal-review-btn').addEventListener('click', () => { if (state.proposal) reviewProposal(state.proposal); });
    $('#change-review-btn').addEventListener('click', () => { if (state.change) showChange(state.change.id); });
    $('#edited-apply-btn').addEventListener('click', () => answerEdits('confirm'));
    $('#edited-undo-btn').addEventListener('click', () => answerEdits('undo'));
    $('#change-approve').addEventListener('click', () => answerChange(true));
    $('#change-reject').addEventListener('click', () => answerChange(false));
    $('#wizard-x').addEventListener('click', closeWizard);
    $('#wizard').addEventListener('cancel', () => { f.elements.password.value = ''; });
    for (const li of $$('#stepper li')) {
      li.addEventListener('click', () => {
        const target = Number(li.dataset.step);
        if (target < wiz.step) { showStep(target); return; }
        for (let i = wiz.step; i < target; i++) {
          if (!validateStep(i)) { showStep(i); return; }
        }
        showStep(target);
      });
    }
  }

  /** Applies or undoes the edits made outside the page. */
  async function answerEdits(action) {
    if (!state.unconfirmed) return;
    for (const b of $$('#edited-banner button')) b.disabled = true;
    try {
      const res = await api('POST', '/api/config/' + action, { id: state.unconfirmed.id });
      const problems = Object.entries(res.problems || {});
      if (action === 'confirm') {
        toast(problems.length ? 'Applied. ' + problems.map(([k, v]) => k + ': ' + v).join('; ') : 'Applied.',
          problems.length ? 'err' : 'ok');
      } else {
        toast('Undone. config.yaml is back to what you last saved here.', 'ok');
      }
    } catch (e) {
      if (!(e instanceof SignedOut)) toast(e.message, 'err');
    } finally {
      for (const b of $$('#edited-banner button')) b.disabled = false;
      await refresh();
    }
  }

  async function start() {
    wire();
    if (!(await signIn())) {
      showView('signedout');
      return;
    }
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
        $('#view-signedout p').textContent = e.message;
      }
    }
  }

  start();
})();
