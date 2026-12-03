(function () {
  'use strict';
  const id = name => document.getElementById(name);
  const tradingDay = /^\d{4}-\d{2}-\d{2}$/;
  let active = false;
  let data = {};
  let pending;
  let sequence = 0;
  let cacheRequest = 0;
  let haveCache = false;
  let renderedScreen = Symbol('initial');
  let renderedHistory = Symbol('initial');
  let message = '';
  let quoteStamp = 0;
  let liveRows = [];
  let expiryTimer;

  function append(parent, tag, value, css) {
    const element = document.createElement(tag);
    if (value !== undefined) element.textContent = value;
    if (css) element.className = css;
    parent.appendChild(element);
    return element;
  }

  function candidates() {
    if (data.screen?.referenceOnly) return [];
    const all = data.screen?.candidates;
    return (Array.isArray(all) ? all : []).filter(s => s && /^\d{6}$/.test(s.code) && typeof s.name === 'string')
      .sort((a, b) => a.rank - b.rank);
  }

  function nameOf(pick) {
    if (pick?.code === 'WAIT') return '持币观察';
    return pick?.code ? [pick.name, pick.code].filter(Boolean).join(' ') : '未选';
  }

  function percent(number, unit) {
    return Number.isFinite(number) ? (number > 0 ? '+' : '') + number.toFixed(2) + unit : '待核';
  }

  function statsCell(cell, value, paired) {
    const gaps = [];
    if (value?.missingN > 0) gaps.push('待核 ' + value.missingN);
    if (value?.excludedN > 0) gaps.push('排除 ' + value.excludedN);
    if (gaps.length) append(cell, 'small', gaps.join(' · ') + ' 笔');
    if (!(paired > 0 && value?.n > 0 && Number.isFinite(value.meanPct))) {
      append(cell, 'span', '待配对');
      if (Number.isInteger(value?.observedN)) append(cell, 'small', '已计价 ' + value.observedN + ' 笔');
      return;
    }
    append(cell, 'b', percent(value.meanPct, '%'));
    append(cell, 'small', '超额 ' + percent(value.meanExcessPct, ' 个点'));
    if (Number.isFinite(value.beatPct)) append(cell, 'small', '跑赢行业 ' + value.beatPct.toFixed(1) + '%');
    if (value.lossN > 0 && Number.isFinite(value.lossMeanPct))
      append(cell, 'small', '亏损 ' + value.lossN + ' 笔，均亏 ' + percent(value.lossMeanPct, '%'));
    else if (value.lossN === 0) append(cell, 'small', '亏损 0 笔');
  }

  function resultText(result) {
    if (!result) return '待核';
    if (result.state === 'ok' && Number.isFinite(result.pct)) {
      return percent(result.pct, '%') + ' · 超额 ' + percent(result.excessPct, ' 个点');
    }
    return result.label || ({pending:'待到期', missing:'缺行情', excluded:'已剔除', unselected:'未复核'}[result.state] || '待核');
  }

  const ageLabels = {first:'首日入选', second:'连续第 2 日', third:'连续 3 日以上', unknown:'起点待核'};
  const advanceLabels = {negative:'低于 0%', under5:'0% 至不足 5%', over5:'5% 及以上', unknown:'涨幅待核'};
  function ageLabel(pick) {
    return ageLabels[pick?.signalAge] || '';
  }

  function renderCohorts(box, study) {
    const panel = append(box, 'details', undefined, 'sizing-details');
    append(panel, 'summary', '信号持续天数与入选前涨幅');
    if (!study || !Object.keys(study[1] || {}).length) {
      append(panel,'p','从新版首次冻结收盘名单后开始累计样本。','hint');
      return;
    }
    const label = append(panel,'label','模拟持有期 ');
    const select = append(label,'select');
    for (const h of [1,3,5]) append(select,'option',h + ' 个交易日').value = String(h);
    const result = append(panel,'div');
    function draw() {
      result.replaceChildren();
      const table = append(result,'table',undefined,'peer-history pool-history');
      const header = append(append(table,'thead'),'tr');
      ['入选天数 / 近 5 日涨幅','行业超额 / 最大不利波动','样本'].forEach(s => append(header,'th',s));
      const body = append(table,'tbody');
      for (const age of Object.keys(ageLabels)) for (const advance of Object.keys(advanceLabels)) {
        const v = study[select.value]?.[age + '/' + advance];
        if (!v) continue;
        const row = append(body,'tr');
        const name = append(row,'th',ageLabels[age]);
        append(name,'small',advanceLabels[advance]);
        const returns = append(row,'td',v.n ? percent(v.excess,' 个点') : '待估值');
        if (v.n) append(returns,'small',percent(v.adverse,'%'));
        const counts = append(row,'td',v.n + ' 股次 / ' + v.days + ' 日');
        const gaps = [v.pending && v.pending+' 待到期', v.missing && v.missing+' 待核', v.excluded && v.excluded+' 剔除'].filter(Boolean);
        if (gaps.length) append(counts,'small',gaps.join(' · '));
      }
    }
    select.addEventListener('change',draw);
    draw();
    append(panel,'p','取全部冻结候选，近 5 日涨幅截至入选收盘。按次日开盘至所选收盘估值，超额对照各股同期行业；最大不利波动取区间最低价相对入场价的跌幅。同日同组取均值，再展示各日中位数。连续名单有断档时保留起点待核。','hint');
  }

  function renderHistory() {
    const box = id('poolPaperBook');
    const book = data.history;
    if (!id('poolPaper').open) return;
    if (!haveCache && !book) {
      box.textContent = cacheRequest ? '正在读取本机纸面记录…' : message;
      return;
    }
    if (renderedHistory === book) return;
    const rowsOpen = box.querySelector('details')?.open === true;
    renderedHistory = book;
    box.replaceChildren();
    if (!Array.isArray(book?.rows) || !book.rows.length) {
      append(box, 'p', '暂无纸面记录。保存首份盘后名单后，这里会跟踪规则与 GPT 的首选。', 'hint');
      return;
    }
    const table = append(box, 'table', undefined, 'peer-history pool-history');
    const header = append(append(table, 'thead'), 'tr');
    ['持有期', '规则首选', 'GPT 首选'].forEach(label => append(header, 'th', label));
    const body = append(table, 'tbody');
    for (const horizon of [1, 5]) {
      const stats = book.stats?.[horizon];
      const paired = Number.isInteger(stats?.pairedN) ? stats.pairedN : 0;
      const row = append(body, 'tr');
      const head = append(row, 'th', horizon + ' 日');
      append(head, 'small', paired + ' 组配对');
      statsCell(append(row, 'td'), stats?.rule, paired);
      statsCell(append(row, 'td'), stats?.ai, paired);
    }
    append(box, 'p', '按次日开盘至第 1、5 个交易日收盘模拟估值。只有双方同日可计价的样本进入收益统计。实际涨停价开盘的样本排除。疑似触及涨停且缺当日限价的样本待核。GPT 持币按 0% 计，用规则首选行业作对照。', 'hint');
    const details = append(box, 'details', undefined, 'sizing-details');
    append(details, 'summary', '查看逐日结果');
    function showRows() {
      if (!details.open) return;
      details.removeEventListener('toggle', showRows);
      const fragment = document.createDocumentFragment();
      for (const row of book.rows) {
        if (!tradingDay.test(row?.date)) continue;
        const entry = append(fragment, 'div', undefined, 'pool-entry');
        append(entry, 'strong', row.date);
        for (const [field, label, group] of [['rulePick','规则','rule'], ['aiPick','GPT','ai']]) {
          append(entry, 'p', label + ' · ' + nameOf(row[field]));
          append(entry, 'small', '1 日 ' + resultText(row.h1?.[group]) + ' ／ 5 日 ' + resultText(row.h5?.[group]));
        }
      }
      details.appendChild(fragment);
    }
    details.addEventListener('toggle', showRows);
    if (rowsOpen) { details.open = true; showRows(); }
    renderCohorts(box,book.signalStudy);
  }

  function renderLive() {
    clearTimeout(expiryTimer);
    const box = id('poolLive');
    const pool = candidates();
    const date = data.screen?.date || '';
    const now = Date.now();
    const day = Number.isFinite(quoteStamp) && quoteStamp > 0
      ? new Date(quoteStamp + 8 * 3600000).toISOString().slice(0, 10) : '';
    const availableAt = Math.max(Date.parse(data.screen?.asOf), data.screen?.frozenAtMs || 0);
    const eligible = active && pool.length > 0 && tradingDay.test(date) && quoteStamp >= availableAt;
    const matches = new Set();
    let until = Infinity;
    if (eligible) for (const row of liveRows) {
      if ((date === day || date === row.priorThrough) && row.until > now &&
          pool.some(s => s.code === row.code && s.sectorCode === row.sectorCode)) {
        matches.add(row.code);
        until = Math.min(until, row.until);
      }
    }
    box.hidden = !active || !pool.length;
    box.classList.toggle('pool-confirmed', matches.size > 0);
    box.textContent = matches.size ? '盘中已通过核验 · ' + pool.filter(s => matches.has(s.code)).map(s => s.name).join('、')
      : '仅供观察 · 暂无通过本轮盘中核验的候选';
    for (const item of id('poolCandidates').querySelectorAll('[data-pool-code]')) {
      const passed = matches.has(item.dataset.poolCode);
      item.textContent = passed ? '盘中已通过' : '仅观察';
      item.classList.toggle('pool-confirmed', passed);
    }
    if (Number.isFinite(until)) expiryTimer = setTimeout(renderLive, Math.max(1, until - Date.now() + 1));
  }

  function render() {
    if (!active) return;
    const screen = data.screen;
    const pool = candidates();
    const top = pool[0];
    const selected = screen?.aiPick;
    const ai = pool.find(s => s.code === selected?.code) || (selected?.code === 'WAIT' ? selected : null);
    const summary = id('poolSummary'), list = id('poolCandidates');
    id('poolRefresh').disabled = Boolean(pending);
    id('discoveryRefresh').disabled = Boolean(pending);
    const showReview = Boolean(top && !ai && (data.reviewable ?? screen?.reviewable));
    id('poolReview').hidden = !showReview;
    id('poolReview').disabled = Boolean(pending) || data.hasKey !== true;
    const reading = cacheRequest && !haveCache ? '正在读取本机收盘名单…' : '';
    const hint = pending ? (pending.action === 'review' ? 'GPT 正在复核候选摘要…' : '正在更新收盘名单与纸面结果…')
      : message || reading || (showReview && data.hasKey !== true ? '在设置中填入 API 密钥后可用 GPT 复核。'
        : showReview ? '手动复核仅向 GPT 发送候选摘要。' : '');
    id('poolStatus').textContent = hint;
    id('poolStatus').hidden = !hint;
    if ((haveCache || screen) && renderedScreen !== screen) {
      renderedScreen = screen;
      renderScreen(screen, pool, top, ai, selected, showReview, summary, list);
    }
    renderHistory();
    renderLive();
    if (!id('discoveryCard').hidden) window.PickDiscovery.render(screen, pending?.action === 'refresh', message || reading);
  }

  function renderScreen(screen, pool, top, ai, selected, showReview, summary, list) {
    summary.replaceChildren();
    list.replaceChildren();
    if (!screen || !tradingDay.test(screen.date)) {
      append(summary, 'p', '尚无盘后名单。收盘后点「更新名单」，即可按规则筛选，无需 GPT。', 'hint');
    } else if (screen.referenceOnly) {
      append(summary, 'p', '本机尚无当日冻结名单。', 'hint');
    } else {
      append(summary, 'p', screen.date + ' 收盘 · ' + (screen.poolPending ? '等待完整筛选' : pool.length + ' 只观察候选 · 本机规则初筛'), 'radar-stamp');
      if (top) {
        append(summary, 'p', '规则观察首位　' + nameOf(top), 'pool-pick');
        append(summary, 'p', [top.sectorName, ageLabel(top), top.track, top.pattern, Number.isFinite(top.aiScore) ? '量化 ' + top.aiScore + ' 分' : ''].filter(Boolean).join(' · '), 'hint');
      } else append(summary, 'p', screen.poolPending ? '历史活跃度待核，盘后观察名单尚未生成。'
        : screen.legacyEmpty ? '旧版记录的观察名单为空，历史覆盖情况待核。' : '本次没有符合盘后规则的股票。');
      if (ai) {
        append(summary, 'p', 'GPT 观察结果　' + nameOf(ai), 'pool-pick');
        if (selected.reason) append(summary, 'p', selected.reason, 'hint');
      } else if (top && !showReview) append(summary, 'p', 'GPT 未参与本期复核。', 'hint');
      pool.forEach((s, i) => {
        const entry = append(list, 'div', undefined, 'pool-entry');
        append(entry, 'strong', (i + 1) + '. ' + nameOf(s));
        append(entry, 'span', undefined, 'pool-check').dataset.poolCode = s.code;
        const checks = screen.discovery?.entryScreen;
        const bias = s.bias20Pct ?? (checks?.date === screen.date ? checks.byCode?.[s.code]?.bias20Pct : null);
        append(entry, 'small', [s.sectorName, ageLabel(s), s.track, window.PickDiscovery.distanceLabel(bias), s.pattern, Number.isFinite(s.aiScore) ? '量化 ' + s.aiScore + ' 分' : '', s.quantSummary || s.reason].filter(Boolean).join(' · '));
      });
      if (screen.coverage) append(list, 'p', screen.coverage, 'hint');
    }
    id('poolDetail').hidden = !list.childElementCount;
    id('poolDetailTitle').textContent = top ? '查看全部 ' + pool.length + ' 只及筛选依据' : '查看筛选范围';
  }

  function cacheResult(value, error, token) {
    if (token !== cacheRequest || !cacheRequest) return;
    cacheRequest = 0;
    if (value && typeof value === 'object') {
      data = value;
      haveCache = true;
    } else if (!pending) {
      message = error || '未能读取手机上的观察名单，请点「更新名单」重试。';
    }
    render();
  }

  function request(action) {
    if (!active || pending) return;
    if (action === 'review') {
      if (!data.hasKey || !(data.reviewable ?? data.screen?.reviewable) || !candidates().length || data.screen.aiPick) return;
    }
    const token = ++sequence;
    pending = {token, action, date:data.screen?.date};
    message = '';
    render();
    try {
      if (action === 'review') window.AndroidHost.reviewPickPool(pending.date, token);
      else window.AndroidHost.refreshPickPool(token);
    } catch (error) {
      receive(null, '手机服务暂不可用，请重试。', token);
    }
  }

  function receive(value, error, token) {
    if (!pending || token !== pending.token) return;
    const was = pending;
    pending = null;
    if (value && typeof value === 'object' && (!data.screen?.date || value.screen?.date >= data.screen.date) &&
        (was.action !== 'review' || value.screen?.date === was.date)) {
      data = value;
      haveCache = true;
      cacheRequest = 0;
      if (!error && was.action === 'refresh' && value.screen && !value.screen.referenceOnly)
        window.OrderAlternatives?.poolUpdated(value.screen.date);
    }
    message = error || '';
    render();
  }

  id('poolRefresh').addEventListener('click', () => request('refresh'));
  id('discoveryRefresh').addEventListener('click', () => request('refresh'));
  id('poolReview').addEventListener('click', () => request('review'));
  id('poolPaper').addEventListener('toggle', () => { if (active) renderHistory(); });
  window.PickPool = {
    receive,
    cacheResult,
    open() {
      active = true;
      if (pending || cacheRequest) { render(); return; }
      message = '';
      cacheRequest = ++sequence;
      render();
      try { window.AndroidHost.requestPickPoolCache(cacheRequest); }
      catch (error) { cacheResult(null, '', cacheRequest); }
    },
    close() {
      active = false;
      clearTimeout(expiryTimer);
      liveRows = [];
      quoteStamp = 0;
    },
    setRadar(stamp, rows) {
      if (!active) return;
      quoteStamp = stamp;
      liveRows = rows;
      renderLive();
    }
  };
})();
