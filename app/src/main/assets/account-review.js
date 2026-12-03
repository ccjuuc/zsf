(() => {
  'use strict';
  const el = id => document.getElementById(id);
  const money = n => Number.isFinite(n) ? n.toLocaleString('zh-CN', {minimumFractionDigits:2, maximumFractionDigits:2}) + ' 元' : '待核对';
  const pct = n => Number.isFinite(n) ? n.toFixed(2) + '%' : '待核对';
  let currentRange = {mode:'all', from:'', to:'', label:'全部', shortTitle:'全部'};
  let stateSeq = 0;
  let stateRequest = 0;
  let refreshTimer = null;
  let refreshAgain = false;
  let shownReport = '';

  function line(box, tag, text) {
    const child = document.createElement(tag);
    child.textContent = text;
    box.appendChild(child);
    return child;
  }
  function more(box, title) {
    const details = line(box, 'details', '');
    line(details, 'summary', title);
    return details;
  }
  function behaviorSummary(box, s, heading) {
    line(box, 'h3', heading);
    if (!s.rounds) { line(box, 'p', '该期没有已清仓的普通买卖轮次。'); return; }
    line(box, 'p', s.rounds + ' 轮，盈利 ' + s.wins + ' 轮，亏损 ' + s.losses + ' 轮' + (s.flat ? '，持平 ' + s.flat + ' 轮' : '') +
      '。平均每个盈利轮次 ' + money(s.meanWin) + '，亏损轮次 ' + money(s.meanLoss) + '。');
    line(box, 'p', '首次卖出前曾低于持仓均价加买的 ' + s.downAddRounds + ' 轮，合计 ' + money(s.downAddGross) +
      '；其余 ' + s.otherRounds + ' 轮合计 ' + money(s.otherGross) + '。');
    line(box, 'small', '同一股票建仓至清仓算一轮，按日汇总，金额为成交价差。分红、费用、未平仓及特殊入账另计。');
  }
  function behavior(box, h, year) {
    if (!h || h.state !== 'ready' || !h.recent) {
      line(box, 'p', h?.reason || '完整买卖轮次待核对。');
      return;
    }
    behaviorSummary(box, h.recent, year + ' 年平仓的普通交易');
  }
  function summarizeEpisodes(episodes, from, to) {
    const matched = (Array.isArray(episodes) ? episodes : []).filter(e =>
      e && typeof e.closeDate === 'string' && e.closeDate >= from && e.closeDate <= to && Number.isFinite(e.gross));
    let wins = 0, losses = 0, gains = 0, lossSum = 0, downAdds = 0, downGross = 0;
    for (const ep of matched) {
      if (ep.gross > 0) { wins++; gains += ep.gross; }
      else if (ep.gross < 0) { losses++; lossSum += ep.gross; }
      if (ep.downAdd) { downAdds++; downGross += ep.gross; }
    }
    const rounds = matched.length, totalGross = gains + lossSum;
    return {
      rounds, wins, losses, flat: rounds - wins - losses,
      meanWin: wins ? gains / wins : NaN,
      meanLoss: losses ? lossSum / losses : NaN,
      downAddRounds: downAdds,
      downAddGross: downGross,
      otherRounds: rounds - downAdds,
      otherGross: totalGross - downGross
    };
  }

  // Strictly scoped to the selected Day / Week / Month — never dumps annual or all-time blocks here.
  function renderPeriodReport(box, d, range) {
    if (!Array.isArray(d.daily)) {
      if (range.mode === 'day' && d.lastDay && d.lastDay.date === range.from) {
        line(box, 'h3', (range.shortTitle || '当日') + '账本盈亏　' + money(d.lastDay.profit));
        if (Number.isFinite(d.lastDay.returnPct)) line(box, 'p', range.from + ' · 当日收益率 ' + pct(d.lastDay.returnPct));
      } else {
        line(box, 'p', '点下方「更新盈亏分析」同步逐日净值序列后，即可按' +
          ({day:'天', week:'周', month:'月'}[range.mode] || '周期') + '独立查看账本盈亏。');
      }
      return;
    }
    const rows = d.daily.filter(r => r && typeof r.date === 'string' && r.date >= range.from && r.date <= range.to);
    const missing = rows.some(r => r.missing || !Number.isFinite(r.profit));
    let sum = 0, upDays = 0, downDays = 0, peak = 0, maxDd = 0;
    for (const r of rows) {
      if (Number.isFinite(r.profit)) {
        sum += r.profit;
        if (r.profit > 0) upDays++;
        else if (r.profit < 0) downDays++;
      }
      if (Number.isFinite(r.nav) && r.nav > 0) {
        if (r.nav > peak) peak = r.nav;
        const dd = peak > 0 ? (peak - r.nav) / peak * 100 : 0;
        if (dd > maxDd) maxDd = dd;
      }
    }
    const label = range.shortTitle || '本期';
    line(box, 'h3', label + '账本盈亏　' + (rows.length === 0 ? '无净值记录' : missing ? '部分日期缺数' : money(sum)));
    if (range.mode === 'day') {
      line(box, 'p', rows.length === 0 ? (range.from + ' 休市或尚未产生该日账本净值。') : (range.from + ' 单日账本净值变动。'));
    } else {
      line(box, 'p', range.from + ' 至 ' + range.to +
        ' · 统计 ' + rows.length + ' 个净值日（红盘 ' + upDays + ' 天、绿盘 ' + downDays + ' 天）' +
        (rows.length >= 2 && peak > 0 ? ' · 期间最大回撤 ' + pct(maxDd) : ''));
    }
    if (d.habits?.state === 'ready' && Array.isArray(d.habits.episodes)) {
      const epStats = summarizeEpisodes(d.habits.episodes, range.from, range.to);
      if (epStats.rounds > 0 || range.mode !== 'day') {
        behaviorSummary(box, epStats, label + '清仓轮次');
      }
    }
  }

  function fullReport(box, d) {
    line(box, 'h3', '账户累计盈亏　' + money(d.profit));
    if (d.from && d.to) line(box, 'p', d.from + ' 至 ' + d.to + ' · 账本收益率 ' + pct(d.returnPct));
    const transfers = d.transfers;
    if (transfers?.items?.length) {
      line(box, 'h3', '扣除单独入账收益后　' + money(transfers.without));
      for (const r of transfers.items) line(box, 'p', (r.name || r.code) + '　' + money(r.profit) + '（入账后卖出）');
    }
    behavior(box, d.habits, d.habits?.year);
    const detail = more(box, '分年盈亏与回撤');
    for (const y of d.years || []) {
      const adj = transfers?.byYear?.find(r => String(r.year) === String(y.year));
      line(detail, 'p', y.year + ' 年　' + money(y.profit) + (adj ? '，扣除单独入账收益后 ' + money(adj.without) : ''));
    }
    if (d.maxDrawdown) line(detail, 'p', '账本净值最大回撤 ' + pct(d.maxDrawdown.pct) + '（' + d.maxDrawdown.from + ' 至 ' + d.maxDrawdown.to + '）');
    if (d.lastDay) line(detail, 'p', d.lastDay.date + ' 账本当日盈亏　' + money(d.lastDay.profit));
    if (d.closed) {
      const z = d.closed, stocks = more(box, '哪些已清仓的证券影响最大');
      line(stocks, 'p', z.count + ' 个标的，盈利 ' + z.winning + ' 个、亏损 ' + z.losing + ' 个。按证券合并多轮交易。');
      for (const [title, rows] of [['亏损最多',z.worst],['盈利最多',z.best]]) {
        if (rows?.length) {
          line(stocks, 'h4', title);
          for (const r of rows.slice(0, 3)) line(stocks, 'p', (r.name || r.code) + '　' + money(r.profit));
        }
      }
    }
  }

  function reset() {
    clearTimeout(refreshTimer);
    refreshTimer = null;
    stateRequest = 0;
    refreshAgain = false;
    shownReport = '';
    el('accountReview').hidden = true;
    el('accountReviewBody').replaceChildren();
    el('journalProfit').parentElement.hidden = false;
  }

  function render(range, state) {
    if (range && typeof range === 'object') currentRange = range;
    let s = state || {};
    if (state === undefined) {
      try { if (window.AndroidHost?.ledgerReviewState) s = JSON.parse(window.AndroidHost.ledgerReviewState()) || {}; }
      catch (_) {}
    }
    const active = s.active === true;
    el('accountReview').hidden = !active;
    el('journalProfit').parentElement.hidden = active;
    const body = el('accountReviewBody');
    if (!active) { body.replaceChildren(); shownReport = ''; return; }
    const isPeriod = currentRange.mode && currentRange.mode !== 'all' && currentRange.from && currentRange.to;
    el('accountReviewTitle').textContent = isPeriod ? (currentRange.shortTitle || '本期') + '账本盈亏' : '全部账本盈亏';
    const r = s.report;
    el('accountReviewLabel').textContent = [s.label, s.lastFlowDay && ('最近实际流水 ' + s.lastFlowDay),
      s.syncedTo && ('已查询至 ' + s.syncedTo)].filter(Boolean).join(' · ');
    const stamp = JSON.stringify([s.label, s.syncedTo, r?.revision, r?.updatedAt, currentRange.mode, currentRange.from, currentRange.to]);
    if (!r || !r.updatedAt || shownReport !== stamp) {
      body.replaceChildren();
      if (r) {
        if (isPeriod) renderPeriodReport(body, r, currentRange);
        else fullReport(body, r);
      }
      shownReport = r ? stamp : '';
    }
    const button = el('updateAccountReview');
    button.disabled = s.busy || !s.connected;
    button.textContent = r ? '更新盈亏分析' : '分析当前账本';
    const hint = s.busy || s.error ? s.status : !s.connected ? '重新连接投资账本后可以更新分析。' :
      r ? (s.refreshSuggested ? '本机流水已重新同步，可更新盈亏分析。' : '分析更新于 ' + new Date(r.updatedAt).toLocaleString('zh-CN', {hour12:false})) :
      '从同花顺核对账户盈亏，在手机上统计买卖轮次。';
    el('accountReviewStatus').textContent = hint || '';
  }
  function stateResult(id, state, error) {
    if (id !== stateRequest) return;
    stateRequest = 0;
    if (error) el('accountReviewStatus').textContent = '未能读取账本分析状态，可重新打开复盘。';
    else render(null, state || {});
    if (refreshAgain) { refreshAgain = false; refresh(); }
  }
  function refresh() {
    if (!window.AndroidHost?.requestLedgerReviewState) { render(); return; }
    if (stateRequest) { refreshAgain = true; return; }
    if (refreshTimer !== null) return;
    refreshTimer = setTimeout(() => {
      refreshTimer = null;
      stateRequest = ++stateSeq;
      try { window.AndroidHost.requestLedgerReviewState(stateRequest); }
      catch (_) { stateResult(stateRequest, null, true); }
    }, 75);
  }
  el('updateAccountReview').onclick = () => {
    const button = el('updateAccountReview');
    button.disabled = true;
    el('accountReviewStatus').textContent = '正在启动账本盈亏分析…';
    try { window.AndroidHost.reviewLedger(); }
    catch (_) { el('accountReviewStatus').textContent = '未能启动账本分析，请重试。'; button.disabled = false; }
  };
  window.AccountReview = {render, reset, refresh, stateResult};
})();
