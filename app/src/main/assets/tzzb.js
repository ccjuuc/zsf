(() => {
  'use strict';
  const el = id => document.getElementById(id);
  const account = el('tzzbAccount');
  const ordinary = 'default-ordinary';
  let lastAccounts = '';
  let pinned = false;
  let selectionMode = ordinary;

  function render() {
    const host = window.AndroidHost;
    const available = host && typeof host.tzzbState === 'function';
    el('tzzbPanel').parentElement.hidden = !available;
    if (!available) return;
    let s;
    try { s = JSON.parse(host.tzzbState()); }
    catch (_) { el('tzzbStatus').textContent = '未能读取账本状态，请重新打开设置。'; return; }
    const rows = Array.isArray(s.accounts) ? s.accounts : [];
    selectionMode = s.selectionMode || ordinary;
    const stamp = JSON.stringify([s.connected, rows, s.selectedKey, selectionMode]);
    if (stamp !== lastAccounts) {
      const old = account.value;
      account.replaceChildren(new Option('请选择账本', ''));
      for (const row of rows) account.add(new Option(row.label, row.key));
      if (!rows.some(row => row.key === old)) pinned = false;
      account.value = pinned ? old : s.selectedKey || '';
      lastAccounts = stamp;
    }
    el('tzzbStatus').textContent = [s.message || (s.connected ? '手机已授权。' : '手机尚未授权。'), s.archive].filter(Boolean).join('\n');
    el('tzzbStatus').classList.toggle('error', !!s.error);
    el('tzzbSelection').hidden = !s.connected || !rows.length;
    el('tzzbConnect').hidden = (s.connected && !s.needsLogin) || s.busy;
    el('tzzbConnect').textContent = s.needsLogin ? '重新授权投资账本' : '授权投资账本';
    el('tzzbSync').hidden = !s.connected;
    el('tzzbSync').textContent = rows.length ? '同步成交' : '同步普通股票账户';
    el('tzzbSync').disabled = s.busy || (rows.length > 0 && !account.value);
    el('tzzbList').hidden = !s.connected || s.busy;
    el('tzzbCancel').hidden = !s.cancellable;
    el('tzzbDisconnect').hidden = !s.connected || s.busy;
    el('tzzbImported').hidden = !s.canUseImported || s.busy;
    el('tzzbAutoRow').hidden = !s.connected || !s.activeKey;
    el('tzzbAuto').checked = !!s.auto;
    el('tzzbAuto').disabled = s.busy;
    account.disabled = s.busy;
    el('tzzbFrom').disabled = s.busy;
    el('tzzbFrom').max = s.today || '';
    el('importHistory').disabled = s.busy;
    el('removeHistory').disabled = s.busy;
  }
  function run(action, ...args) {
    const progress = {listTzzb:'正在读取账本列表…', syncTzzb:'正在启动成交同步…', cancelTzzb:'正在取消…'}[action];
    if (progress) el('tzzbStatus').textContent = progress;
    try { window.AndroidHost[action](...args); }
    catch (_) { el('tzzbStatus').textContent = '操作未启动，请返回设置重试。'; }
  }
  account.addEventListener('change', () => {
    pinned = true;
    el('tzzbSync').disabled = account.disabled || !account.value;
  });
  el('tzzbConnect').onclick = () => run('connectTzzb');
  el('tzzbList').onclick = () => run('listTzzb');
  el('tzzbSync').onclick = () => {
    const from = el('tzzbFrom');
    if (el('tzzbSelection').hidden) run('syncTzzb', ordinary, '');
    else if (from.reportValidity() && account.value) {
      run('syncTzzb', pinned ? account.value : selectionMode, from.value);
    }
  };
  el('tzzbCancel').onclick = () => run('cancelTzzb');
  el('tzzbDisconnect').onclick = () => run('disconnectTzzb');
  el('tzzbAuto').onchange = event => run('setTzzbAuto', event.target.checked);
  el('tzzbImported').onclick = () => run('useImportedTzzb');
  window.TzzbPanel = {render};
})();
