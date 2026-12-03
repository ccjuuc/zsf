(function () {
  'use strict';
  const id = key => document.getElementById(key);
  const stashKey = 'trade-check.discovery-watchlist.v1';
  let discovery;
  let entries;
  let lastScreen = Symbol('initial');
  let expanded = false;
  let nearMa20 = false;
  let mode = 'profiles';
  const selections = {profiles:'', sectors:''};
  let saved;
  let savedCodes;
  let savedRendered = false;

  function add(parent, tag, text) {
    const el = document.createElement(tag);
    if (text !== undefined) el.textContent = text;
    parent.appendChild(el);
    return el;
  }

  function fmt(n, suffix, signed) {
    return Number.isFinite(n) ? (signed && n > 0 ? '+' : '') + n.toFixed(2) + suffix : '—';
  }

  function distanceLabel(value) {
    if (!Number.isFinite(value)) return '距20日线待核';
    if (value < 0 && value.toFixed(2) === '-0.00') return '距20日线略低于0%';
    if (value < 5 && value.toFixed(2) === '5.00') return '距20日线略低于+5%';
    return '距20日线 ' + fmt(value, '%', true);
  }

  function loadSaved() {
    if (saved) return;
    try {
      const raw = JSON.parse(localStorage.getItem(stashKey) || '[]');
      if (Array.isArray(raw)) saved = raw.filter(s => s && /^\d{6}$/.test(s.code) && typeof s.name === 'string');
    } catch (error) {}
    if (!saved) saved = [];
    savedCodes = new Set(saved.map(s => s.code));
  }

  function toggleSaved(row) {
    const old = saved;
    saved = savedCodes.has(row.code) ? saved.filter(s => s.code !== row.code)
      : [...saved, {code:row.code, name:row.name, sectorName:row.sectorName || ''}];
    try {
      if (saved.length) localStorage.setItem(stashKey, JSON.stringify(saved));
      else localStorage.removeItem(stashKey);
    }
    catch (error) {
      saved = old;
      id('discoveryStatus').textContent = '自选保存失败，请检查手机存储空间再重试。';
      return;
    }
    const exists = saved.length > old.length;
    if (exists) savedCodes.add(row.code);
    else savedCodes.delete(row.code);
    for (const button of id('discoveryTable').querySelectorAll('button[data-code]')) {
      if (button.dataset.code === row.code) updateSavedButton(button, row);
    }
    updateSavedTitle();
    if (savedRendered) {
      const el = id('savedPicks');
      if (exists) {
        if (!old.length) el.replaceChildren();
        addSavedRow(el, row);
      } else {
        el.querySelector('[data-saved-code="' + row.code + '"]')?.remove();
        if (!saved.length) add(el, 'p', '尚无自选。可在候选表中加入股票。');
      }
    }
  }

  function updateSavedButton(btn, row) {
    const exists = savedCodes.has(row.code);
    btn.textContent = exists ? '移除自选' : '加入自选';
    btn.setAttribute('aria-label', btn.textContent + ' ' + row.name);
  }

  function savedButton(parent, row, focusList) {
    const btn = add(parent, 'button');
    btn.type = 'button';
    btn.dataset.code = row.code;
    updateSavedButton(btn, row);
    btn.addEventListener('click', () => {
      toggleSaved(row);
      if (focusList === 'savedPicks') {
        (id(focusList).querySelector('button[data-code="' + row.code + '"]') || id('savedPicksTitle')).focus();
      }
    });
  }

  function orderButton(parent, row) {
    const btn = add(parent, 'button', '核对这只');
    btn.type = 'button';
    btn.className = 'check-picked';
    btn.setAttribute('aria-label', '核对 ' + row.name + ' 的委托');
    btn.addEventListener('click', () => window.tradeCheck.checkDiscovered(row.code, row.name));
  }

  function updateSavedTitle() {
    id('savedPicksTitle').textContent = '我的自选（' + saved.length + '）';
  }

  function addSavedRow(el, row) {
    const line = add(el, 'div');
    line.className = 'saved-pick';
    line.dataset.savedCode = row.code;
    add(line, 'span', [row.name, row.code, row.sectorName].filter(Boolean).join(' · '));
    const actions = add(line, 'div');
    savedButton(actions, row, 'savedPicks');
    orderButton(actions, row);
  }

  function renderSaved() {
    if (savedRendered || !id('savedPicksTitle').parentElement.open) return;
    loadSaved();
    const fragment = document.createDocumentFragment();
    if (!saved.length) add(fragment, 'p', '尚无自选。可在候选表中加入股票。');
    else for (const row of saved) addSavedRow(fragment, row);
    id('savedPicks').replaceChildren(fragment);
    savedRendered = true;
  }

  id('savedPicksTitle').parentElement.addEventListener('toggle', renderSaved);
  function groups() {
    const list = discovery?.[mode];
    const groups = Array.isArray(list) ? list.filter(s => s && (mode === 'profiles' ? s.id && s.label : s.sectorCode && s.sectorName)) : [];
    if (mode === 'profiles' && discovery) groups.unshift({id:'entry', label:'收盘盈亏比达标',
      description:'优选 VCP口袋支点、多头缩量回踩等五大形态且 BIAS5 不追高、止损 ≤12%、至 20/60 日高点盈亏比 ≥2∶1 的收盘达标股；次日按委托价复核。',
      rows:entries?.rows || [], matched:entries?.matched || 0});
    return groups;
  }

  function renderRows() {
    const byProfile = mode === 'profiles';
    const group = groups().find(s => (byProfile ? s.id : s.sectorCode) === selections[mode]);
    const all = (Array.isArray(group?.rows) ? group.rows : []).filter(s => s && /^\d{6}$/.test(s.code) && s.name);
    const distance = row => entries?.byCode?.[row.code]?.bias20Pct ?? row.bias20Pct;
    const filtered = nearMa20 ? all.filter(row => {
      const value = distance(row);
      return Number.isFinite(value) && value >= 0 && value < 5;
    }) : all;
    const rows = group?.id === 'entry' && !nearMa20 && entries?.displayLimit > 0
      ? filtered.slice(0, entries.displayLimit) : filtered;
    const visible = expanded ? rows : rows.slice(0, 3);
    id('discoveryBasis').textContent = byProfile ? group?.description || '' : group ?
      ['行业涨跌 ' + fmt(group.dayPct, '%', true), '上涨占比 ' + fmt(group.breadthPct, '%'),
        Number.isInteger(group.quoteCount) ? '按 ' + group.quoteCount + ' 只有效报价计算' : ''].filter(Boolean).join(' · ') : '';
    if (!byProfile && group) {
      const b = group.breakouts;
      if (b && b.date === discovery.date && b.asked) {
        const seen = b.verified + '/' + b.asked + ' 只日线已核，行业可选 ' + b.eligible + ' 只';
        const ratio = b.crossed ? '，守住率 ' + Math.round(b.held*100/b.crossed) + '%' + (b.crossed < 3 || b.verified < 5 ? '（小样本）' : '') : '';
        const result = b.verified > 0 ? '盘中突破 ' + b.crossed + ' 只，收盘守住 ' + b.held + ' 只' + ratio
          : entries?.breakoutSettled === false ? '等待 15:30 后核对收盘日线' : '突破情况待核';
        const method = b.method === 'panel' ? '行业按代码等距抽样' : '本行业策略候选样本';
        id('discoveryBasis').textContent += '。' + b.date + ' ' + method + ' · ' + result + '（' + seen + '）。比较此前 20 个交易日最高价。';
      } else {
        id('discoveryBasis').textContent += '。本行业暂无突破样本。';
      }
    }
    const count = byProfile ? group?.matched : group?.count;
    const scope = Number.isInteger(count) ? (byProfile ? '命中 ' : '行业可选 ') + count + ' 只 · ' : '';
    id('discoveryCount').textContent = group?.id === 'entry'
      ? (entries ? '入围 ' + entries.sample + ' 只 · ' + (count || 0) + ' 只达标 · ' + entries.pending + ' 只待核'
          + (rows.length ? ' · 显示 ' + visible.length + ' 只' : count ? '' : '。本轮暂无已核实的入场候选。')
        : '此快照尚无入场核验。更新选股后可查看收盘候选。')
      : !group ? (byProfile ? '本期暂无可浏览的选股策略。' : '本期暂无已覆盖行业。')
        : scope + (rows.length ? '展示 ' + visible.length + ' 只候选' : nearMa20 && all.length ? '展示 0 只' : '本组暂无候选');
    const status = id('bias20Status');
    status.hidden = !nearMa20;
    if (nearMa20) {
      const missing = all.filter(row => !Number.isFinite(distance(row))).length;
      status.textContent = '本组 ' + all.length + ' 只中，' + rows.length + ' 只符合区间，' + missing + ' 只均线待核。';
    }
    id('bias20All').setAttribute('aria-pressed', String(!nearMa20));
    id('bias20Near').setAttribute('aria-pressed', String(nearMa20));
    const more = id('discoveryMore');
    more.hidden = rows.length <= 3;
    more.textContent = expanded ? '收起候选' : '展开其余 ' + (rows.length - visible.length) + ' 只';
    more.setAttribute('aria-expanded', String(expanded));
    const box = id('discoveryTable');
    box.replaceChildren();
    if (!rows.length) return;
    const list = add(box, 'div');
    list.className = 'pick-card-list';
    list.setAttribute('aria-label', '收盘研究候选横向比较');
    for (const row of visible) {
      const card = add(list, 'article');
      card.className = 'pick-card';
      const top = add(card, 'div');
      top.className = 'pick-card-top';
      const titleBox = add(top, 'div');
      titleBox.className = 'pick-card-title';
      add(titleBox, 'b', row.name);
      add(titleBox, 'small', row.code);
      if (row.sectorName) {
        const sec = add(titleBox, 'span', row.sectorName);
        sec.className = 'pick-sector-tag';
      }
      const priceBox = add(top, 'div');
      priceBox.className = 'pick-card-price';
      add(priceBox, 'strong', fmt(row.close, ' 元'));
      const chg = add(priceBox, 'span', fmt(row.dayPct, '%', true));
      chg.className = 'chg-pill ' + (row.dayPct > 0 ? 'chg-up' : row.dayPct < 0 ? 'chg-down' : 'chg-flat');

      const v = entries?.byCode?.[row.code];
      const ribbon = add(card, 'div');
      ribbon.className = 'pick-ribbon';
      const badge = add(ribbon, 'span', v?.note || '入场条件待核');
      badge.className = 'verdict-pill verdict-' + (v?.state || 'unknown');
      if (Number.isFinite(v?.aiScore)) {
        const sc = add(ribbon, 'span', '量化 ' + v.aiScore + ' 分');
        sc.className = 'score-pill';
      }
      if (Number.isInteger(row.rps5)) {
        const rps = add(ribbon, 'span', 'RPS ' + row.rps5);
        rps.className = 'bias-pill' + (row.rps5 >= 80 ? ' score-pill' : '');
      }
      if (Number.isFinite(v?.profitChipPct)) {
        const cp = add(ribbon, 'span', '获利盘 ' + Math.round(v.profitChipPct) + '%');
        cp.className = 'bias-pill';
      }
      if (Number.isFinite(v?.bias5Pct)) {
        const bs = add(ribbon, 'span', 'BIAS5 ' + fmt(v.bias5Pct, '%', true));
        bs.className = 'bias-pill' + (v.bias5Pct > 5 ? ' bias-hot' : '');
      }
      const bias = distance(row);
      const ma20 = add(ribbon, 'span', distanceLabel(bias));
      ma20.className = Number.isFinite(bias) && bias >= 5 ? 'bias-pill bias-hot' : 'bias-pill';

      const grid = add(card, 'div');
      grid.className = 'pick-metrics';
      const m1 = add(grid, 'div');
      add(m1, 'small', '盈亏比 / 目标区间');
      if (Number.isFinite(v?.ratio)) {
        const ratio = v.ratio < 2 && v.ratio.toFixed(2) === '2.00' ? '略低于2' : v.ratio.toFixed(2);
        add(m1, 'b', '盈亏比 ' + ratio + '∶1');
      } else add(m1, 'b', '—');
      if (Number.isFinite(v?.stop) && Number.isFinite(v?.target)) {
        const tgtName = v?.targetSource === '60日高点' ? '60日高 ' : '20日高 ';
        add(m1, 'span', '5日低 ' + v.stop + ' · ' + tgtName + v.target);
      }

      const m2 = add(grid, 'div');
      add(m2, 'small', '止损与近5日');
      add(m2, 'b', Number.isFinite(v?.riskPct) ? '回到5日低点 −' + v.riskPct.toFixed(2) + '%' : '止损待核');
      add(m2, 'span', '近5日 ' + fmt(row.fiveDayPct, '%', true));

      const m3 = add(grid, 'div');
      add(m3, 'small', '成交额 / 换手率');
      add(m3, 'b', fmt(row.amountYi, ' 亿'));
      add(m3, 'span', '换手 ' + fmt(row.turnoverPct, '%'));

      const m4 = add(grid, 'div');
      add(m4, 'small', '估值 PE / PB');
      add(m4, 'b', 'PE ' + fmt(row.pe, ''));
      add(m4, 'span', 'PB ' + fmt(row.pb, ''));

      const reason = add(card, 'p');
      reason.className = 'pick-reason';
      reason.textContent = [row.reason || '本项依据待核', v?.quantSummary || row.quantSummary || ''].filter(Boolean).join(' ');

      const actions = add(card, 'div');
      actions.className = 'pick-actions';
      savedButton(actions, row, 'discoveryTable');
      orderButton(actions, row);
    }
  }

  function setMode(next) {
    if (next !== mode) expanded = false;
    mode = next;
    const byProfile = mode === 'profiles';
    id('byProfile').setAttribute('aria-pressed', String(byProfile));
    id('bySector').setAttribute('aria-pressed', String(!byProfile));
    id('discoveryFilterLabel').textContent = byProfile ? '选股策略' : '浏览行业';
    const select = id('discoveryFilter');
    const options = document.createDocumentFragment();
    for (const group of groups()) {
      const option = add(options, 'option', byProfile ? (group.id === 'relative' ? '双强涨幅观察' : group.label) : group.sectorName);
      option.value = byProfile ? group.id : group.sectorCode;
    }
    select.replaceChildren(options);
    select.disabled = !select.options.length;
    if ([...select.options].some(opt => opt.value === selections[mode])) select.value = selections[mode];
    selections[mode] = select.value;
    renderRows();
  }

  id('byProfile').addEventListener('click', () => { if (mode !== 'profiles') setMode('profiles'); });
  function setDistanceFilter(enabled) {
    if (enabled === nearMa20) return;
    nearMa20 = enabled;
    expanded = false;
    renderRows();
  }
  id('bias20All').addEventListener('click', () => setDistanceFilter(false));
  id('bias20Near').addEventListener('click', () => setDistanceFilter(true));
  id('bySector').addEventListener('click', () => { if (mode !== 'sectors') setMode('sectors'); });
  id('discoveryFilter').addEventListener('change', event => {
    expanded = false;
    selections[mode] = event.target.value;
    renderRows();
  });
  id('discoveryMore').addEventListener('click', () => { expanded = !expanded; renderRows(); });
  window.PickDiscovery = {
    distanceLabel,
    render(screen, loading, message) {
      loadSaved();
      discovery = screen?.discovery;
      entries = discovery?.entryScreen?.date === screen?.date ? discovery?.entryScreen : null;
      const basis = discovery ? screen.date + (screen.referenceOnly ? ' · 随版本附带的收盘研究' : ' 收盘数据 · 本机筛选，无需 GPT') : '';
      id('discoveryStatus').textContent = [basis, message || (loading ? '正在更新收盘筛选…' :
        !discovery ? '点击「更新选股」获取最近已完成交易日的候选。' : '')].filter(Boolean).join('。');
      if (screen === lastScreen) return;
      const firstRender = typeof lastScreen === 'symbol';
      lastScreen = screen;
      id('discoveryFilters').hidden = !discovery;
      id('discoveryScope').textContent = [discovery?.scope, entries?.bias20Source,
        '收盘核验综合覆盖「回踩蓄势起涨」候选最多25只、「双强涨幅观察」候选最多25只（每行业最多2只）及本次盘后观察名单，计算通达信/同花顺经典技术形态（多头回踩、倍量突破、MACD/KDJ/RSI共振、超跌反转）与多因子评分。达标股优先展示形态共振与高评分且止损紧凑的标的。'].filter(Boolean).join(' ');
      setMode(mode);
      if (firstRender) { updateSavedTitle(); renderSaved(); }
    }
  };
})();
