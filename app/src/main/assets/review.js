'use strict';

(function () {
  const id = function (name) { return document.getElementById(name); };
  const ruleKey = 'trade-check.personal-rules.v1';
  const maxMoney = 99999999999999; // Amounts are integer thousandths of a yuan.
  const emptyIntro = '从安卓分享菜单发送委托截图，也可以手动填写。';
  let rules = {amount: '', position: '', lossBudget: '', lossCostReserve: ''};
  let page = 'order';
  let marketCenterMode = false;
  let setup = {mode: 'phone', hasKey: false, hasHistory: false, paired: false, historyStatus: ''};
  let awaitingImage = false;
  let screenshotReviewState = 'idle';
  const editedFields = new Set();
  const fieldLabels = {side: '委托方向', code: '证券代码', price: '委托价格', quantity: '委托数量'};
  let storageIssue = false;
  let nextRequest = 0;
  let pendingRequest = '';
  let submittedOrder = null;
  let requestTimeout = null;

  function clean(text) {
    return String(text || '').normalize('NFKC').trim();
  }

  function decimal(text, precision, max) {
    const value = clean(text);
    if (!/^(?:\d+(?:\.\d+)?|\.\d+)$/.test(value)) return null;
    const parts = value.split('.');
    const fraction = parts[1] || '';
    if (fraction.length > precision) return null;
    const scaled = Number((parts[0] || '0') + (fraction + '000').slice(0, precision));
    return Number.isSafeInteger(scaled) && scaled <= max ? scaled : null;
  }

  function money(mills) {
    const whole = String(Math.floor(mills / 1000)).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
    const fraction = ('00' + (mills % 1000)).slice(-3);
    return whole + '.' + (fraction[2] === '0' ? fraction.slice(0, 2) : fraction);
  }

  function selectedValue(name) {
    const selected = document.querySelector('input[name="' + name + '"]:checked');
    return selected ? selected.value : '';
  }

  function resetError(name) {
    id(name).textContent = '';
    id(name).hidden = true;
  }

  function invalid(box, message, input) {
    id(box).textContent = message;
    id(box).hidden = false;
    if (input) input.focus();
    return null;
  }

  function loadRules() {
    try {
      const saved = localStorage.getItem(ruleKey);
      if (!saved) return;
      const values = JSON.parse(saved);
      if (!values || typeof values.amount !== 'string' || typeof values.position !== 'string' ||
          (values.amount && !(decimal(values.amount, 3, maxMoney) > 0)) ||
          (values.position && !(decimal(values.position, 2, 10000) > 0))) {
        throw new Error('Invalid rule preferences');
      }
      const updated = {
        amount: values.amount ? String(Number(values.amount)) : '',
        position: values.position ? String(Number(values.position)) : ''
      };
      for (const key of ['lossBudget', 'lossCostReserve']) {
        const value = values[key] === undefined ? '' : values[key];
        if (typeof value !== 'string' || (value && decimal(value, 2, Math.floor(maxMoney / 10)) === null)) {
          throw new Error('Invalid risk preferences');
        }
        updated[key] = value;
      }
      rules = updated;
    } catch (error) {
      storageIssue = true;
    }
  }

  function refreshOrder() {
    const stockName = id('manualStockName');
    if (stockName.dataset.code !== clean(id('code').value)) {
      stockName.hidden = true;
      stockName.textContent = '';
      delete stockName.dataset.code;
    }
    const count = [rules.amount, rules.position, rules.lossBudget].filter(Boolean).length;
    id('orderRules').textContent = storageIssue ? '已启用本机纪律核对。附加上限读取失败，请在设置中核对。'
      : count ? '已启用本机纪律核对 · 已设置 ' + count + ' 项附加规则' : '已启用本机纪律核对';
    const side = selectedValue('side');
    const market = id('market').checked;
    id('price').disabled = market;
    id('price').placeholder = market ? '待成交' : '0.00';
    id('accountFields').hidden = !rules.position || side !== '买入' || market;
    id('buyPlan').hidden = side !== '买入';
    id('sellPlan').hidden = side !== '卖出';
    id('openNoteOrder').hidden = !/^\d{6}$/.test(clean(id('code').value));
  }

  function goTo(next, focusHeading) {
    const previous = page;
    if (page === 'journal' && next !== 'journal') leaveJournal();
    if (page === 'radar' && next !== 'radar') {
      clearTimeout(radarRefreshTimer);
      clearTimeout(radarExpiryTimer);
      window.PickPool.close();
      if (marketReturnReport && next !== 'result') clearAnalysis();
      marketReturnReport = false;
      id('returnToOrderReport').hidden = true;
    }
    if (page === 'order' && ['rules', 'journal', 'radar'].includes(next) && screenshotReviewState !== 'idle') {
      cancelScreenshotReview();
      setScreenshotStatus('本次截图分析已停止，可以重新分析。');
    }
    if (next !== 'result' && page === 'result' && !marketReturnReport) clearAnalysis();
    page = next;
    ['order', 'rules', 'guide', 'result', 'journal', 'radar'].forEach(function (name) {
      id(name + 'Page').hidden = name !== next;
    });
    id('openRules').hidden = next === 'rules' || next === 'guide';
    if (id('appTabBar')) id('appTabBar').hidden = (next === 'rules' || next === 'guide' || next === 'result');
    syncTabs();
    if (next === 'order' || (next === 'rules' && previous !== 'guide')) readSetup();
    if (next === 'order') refreshOrder();
    window.scrollTo(0, 0);
    if (focusHeading) id(next + 'Title').focus();
  }

  function openRules() {
    id('pairingCode').value = '';
    resetError('modeError');
    resetError('deviceError');
    resetError('pairError');
    id('amountLimit').value = rules.amount;
    id('positionLimit').value = rules.position;
    id('lossBudget').value = rules.lossBudget;
    id('extraRules').open = Boolean(rules.amount || rules.position || rules.lossBudget);
    resetError('rulesError');
    goTo('rules', true);
  }

  const radarHeadings = {risk: '大盘走弱 · 复核减仓', rebound: '企稳反弹已确认', watch: '继续观察', unavailable: '行情依据不足'};
  let radarLoading = false;
  let radarExpiryTimer;
  let radarRefreshTimer;
  let reportExpiryTimer;
  let decisionTimer;
  let currentDecision;
  let sectorExpiry;
  let marketReturnReport = false;
  let comparisonRefresh = null;
  let comparisonSequence = 0;

  function radarExpiry(snapshot) {
    const stamp = Date.parse(snapshot.asOf);
    if (!Number.isFinite(stamp) || stamp > Date.now() + 1000) return 0;
    const local = new Date(stamp + 8 * 3600000);
    const minute = local.getUTCHours() * 60 + local.getUTCMinutes();
    const end = minute >= 570 && minute < 690 ? 690 : minute >= 780 && minute < 897 ? 897 : 0;
    if (!end) return 0;
    const sessionEnd = stamp + (end - minute) * 60000 - local.getUTCSeconds() * 1000 - local.getUTCMilliseconds();
    return Math.min(stamp + 180000, sessionEnd, Number.isFinite(snapshot.validUntilMs) ? snapshot.validUntilMs : Infinity);
  }

  function validPayoff(plan) {
    return plan && plan.available === true && [plan.entry, plan.target, plan.stop, plan.ratio].every(Number.isFinite) &&
      0 < plan.stop && plan.stop < plan.entry && plan.entry < plan.target;
  }

  function renderActivityScreen(parent, screen) {
    const label = {pass:'已通过', block:'暂停买入和加仓', unknown:'待核实'}[screen.state] || '待核实';
    addText(parent, 'p', '历史涨幅门槛 · ' + label).className = 'payoff-formula';
    if (present(screen.summary)) addText(parent, 'p', screen.summary);
    if (screen.breakout150 && present(screen.breakout150.summary)) addText(parent, 'p', screen.breakout150.summary);
  }

  function renderPayoff(parent, plan) {
    if (!validPayoff(plan)) {
      addText(parent, 'p', present(plan.summary) ? plan.summary : '尚无可核实的上方目标与下方失效位，继续观察。');
      return;
    }
    const up = 100 * (plan.target - plan.entry) / plan.entry;
    const down = 100 * (plan.entry - plan.stop) / plan.entry;
    const price = amount => Number(amount.toFixed(4)).toLocaleString('zh-CN', {minimumFractionDigits:2, maximumFractionDigits:4});
    addText(parent, 'p', (plan.priceBasis || '参考价') + ' ' + price(plan.entry) + ' 元 · ' + (plan.targetSource || '目标') + ' ' + price(plan.target) +
      ' 元（+' + up.toFixed(2) + '%）· 失效位 ' + price(plan.stop) + ' 元（−' + down.toFixed(2) + '%）');
    const ratioText = !plan.qualified && plan.ratio < 2 && plan.ratio.toFixed(2) === '2.00' ? '不足 2.00' : plan.ratio.toFixed(2);
    addText(parent, 'p', '收益风险比 ' + ratioText + ' 倍' +
      (plan.qualified ? ' · 达到空间门槛' : ' · 未达 2 倍门槛')).className = 'payoff-formula';
    if (plan.observationOnly) addText(parent, 'p', plan.observationOnlyReason || '仅供观察，等实际入场条件确认。');
    if (Number.isSafeInteger(plan.shares) && plan.shares > 0 && Number.isFinite(plan.grossRewardYuan) && Number.isFinite(plan.riskYuan)) {
      addText(parent, 'p', '按 ' + plan.shares + ' 股测算，上行空间 ' + price(plan.grossRewardYuan) + ' 元，下行空间 ' + price(plan.riskYuan) + ' 元。');
    }
    if (present(plan.priceAsOf)) addText(parent, 'p', '行情截至 ' + dateText(plan.priceAsOf)).className = 'radar-stamp';
    if (present(plan.asOf)) addText(parent, 'p', '参考日线截至 ' + dateText(plan.asOf)).className = 'radar-stamp';
  }

  function renderRadarStock(list, stock) {
    const row = document.createElement('li');
    row.className = 'radar-stock-card';
    addText(row, 'div', stock.name + ' ' + stock.code).className = 'radar-stock-title';
    list.appendChild(row);
    if (stock.payoff) renderPayoff(row, stock.payoff);
    if (present(stock.reason)) addText(row, 'p', stock.reason);
    if (present(stock.recovery?.summary)) addText(row, 'p', '个股对板块 · ' + stock.recovery.summary);
    if (present(stock.liquiditySummary)) addText(row, 'p', stock.liquiditySummary);
    if (!Number.isFinite(stock.amplitudePct) || !Number.isFinite(stock.amountYuan)) return;
    const details = document.createElement('details');
    details.className = 'sizing-details';
    addText(details, 'summary', '查看振幅与行情时间');
    addText(details, 'p', '当日振幅 ' + stock.amplitudePct.toFixed(2) + '%，成交额 ' +
      (stock.amountYuan / 1e8).toFixed(2) + ' 亿元。');
    if (present(stock.asOf)) addText(details, 'p', '价格截至 ' + dateText(stock.asOf));
    if (present(stock.volumeBarEnd)) addText(details, 'p', '五分钟成交量截至 ' + dateText(stock.volumeBarEnd) +
      (present(stock.volumeSource) ? ' · ' + stock.volumeSource : ''));
    if (stock.activityScreen) renderActivityScreen(details, stock.activityScreen);
    row.appendChild(details);
  }

  function verifiedRanks(evidence) {
    if (!evidence) return false;
    const {sampleSize, received, dayRank, fiveDayRank, amountRank} = evidence;
    return Number.isSafeInteger(sampleSize) && Number.isSafeInteger(received) &&
      sampleSize >= 6 && sampleSize <= received && received <= 20 && sampleSize * 3 >= received * 2 &&
      [dayRank, fiveDayRank, amountRank].every(rank => Number.isSafeInteger(rank) && rank >= 1 && rank <= Math.ceil(sampleSize / 3));
  }

  function recoveryEvidence(result, code, benchmark) {
    if (result?.available === false) return present(result.reason);
    return result?.available === true && result.subjectCode === code && result.referenceCode === benchmark &&
      present(result.peakDate) && present(result.troughDate) && result.peakDate < result.troughDate &&
      Number.isFinite(result.subject?.recoveredPct) && Number.isFinite(result.reference?.recoveredPct) &&
      Number.isFinite(result.reboundGapPp);
  }

  function verifiedFormation(sector) {
    return ['window20', 'fromHigh'].includes(sector.formationFrame) && /^\d{4}-\d{2}-\d{2}$/.test(sector.formationFrom) &&
      /^\d{4}-\d{2}-\d{2}$/.test(sector.priorThrough) && sector.formationFrom < sector.priorThrough &&
      ['intraday', 'priorClose'].includes(sector.stabilizationFrame) &&
      Number.isFinite(sector.formationSectorPct) && Number.isFinite(sector.formationBenchmarkPct) &&
      sector.formationSectorPct > -100 && sector.formationSectorPct <= -5 && sector.formationBenchmarkPct > -100 &&
      sector.formationBenchmarkPct - sector.formationSectorPct + 0.011 >= 2;
  }

  function verifiedParticipation(sector, joint, quoteMs) {
    const p = sector.participation;
    if (!p || p.sectorCode !== sector.code || p.confirmationAsOfMs !== joint - 60000 || p.asOfMs !== quoteMs ||
        p.validUntilMs !== quoteMs + 180000 || ![p.universe,p.target,p.verified].every(Number.isSafeInteger) ||
        p.universe < 10 || p.universe > 300 || p.target !== Math.min(24,p.universe) ||
        p.sampled !== (p.universe > 24) || p.verified > p.target ||
        (p.sampled ? p.verified < 20 : p.verified * 3 < p.target * 2)) return false;
    const counts = p.verifiedQuartiles;
    if (!Array.isArray(counts) || counts.length !== 4 || !counts.every(n => Number.isSafeInteger(n) &&
        n >= (p.sampled ? 1 : 0) && n <= Math.ceil(p.target/4)) || counts.reduce((sum,n) => sum+n, 0) !== p.verified) return false;
    return ['', 'early'].every(prefix => {
      const get = key => p[prefix ? prefix + key[0].toUpperCase() + key.slice(1) : key];
      const stable = get('stable'), largestStable = get('largestStable');
      const amount = get('stableAmountYuan'), total = get('totalAmountYuan'), biggest = get('largestAmountYuan');
      const other = amount - (largestStable ? biggest : 0);
      return typeof largestStable === 'boolean' && Number.isInteger(stable) && stable <= p.verified &&
        stable * 5 >= p.target * 3 && get('exLargestStable') === stable - Number(largestStable) &&
        get('exLargestStable') * 2 > p.verified - 1 && [amount,total,biggest].every(Number.isFinite) &&
        biggest > 0 && biggest < total && amount <= total && amount * 2 > total && other * 2 > total-biggest &&
        other <= total-biggest+0.01 && Math.abs(get('supportAmountPct') - 100*amount/total) < 1e-7 &&
        Math.abs(get('exLargestAmountPct') - 100*other/(total-biggest)) < 1e-7;
    });
  }

  function renderRadar(parent, snapshot, view) {
    parent.textContent = '';
    const state = Object.prototype.hasOwnProperty.call(radarHeadings, snapshot.state) ? snapshot.state : 'unavailable';
    const actionable = state === 'risk' || state === 'rebound';
    const historical = view === 'journal';
    const expiry = radarExpiry(snapshot);
    const joint = snapshot.marketConfirmedAtMs;
    const previousRules = historical && [2,3].includes(snapshot.reboundRuleVersion);
    const stamp = Date.parse(snapshot.asOf);
    const poolMatches = [];
    const ordered = (snapshot.reboundRuleVersion === 4 || previousRules) && Number.isSafeInteger(joint) && joint > 0 && joint <= stamp;
    const valid = actionable && snapshot.alertable === true && (historical || (Date.now() < expiry &&
      (state !== 'rebound' || (snapshot.live === true && ordered))));
    const title = actionable && !valid ? '信号已失效，等待新行情' : radarHeadings[state];
    parent.classList.add('radar-block');
    const label = addText(parent, 'p', (historical ? '当时判断 · ' : '') + title);
    label.className = 'radar-signal' + (valid ? ' radar-' + state : '');
    if (present(snapshot.market)) {
      renderRadarVisuals(parent, snapshot.market);
      addText(parent, 'p', snapshot.market).className = 'radar-raw-note';
    }
    if (state === 'watch' && !historical) addText(parent, 'p', '本轮观察，暂无新的买入推荐。');
    if (valid && state === 'risk') addText(parent, 'p', '暂停新增。已有持仓先复核触发退出条件、或持续弱于板块的股票，再核对可卖股数。');
    if (valid && state === 'rebound') {
      const legacy = historical && (!snapshot.reboundRuleVersion || snapshot.reboundRuleVersion === 1);
      const sectors = Array.isArray(snapshot.sectors) ? snapshot.sectors.filter(s => s && present(s.name) && (legacy ||
        (ordered && verifiedFormation(s) && (snapshot.reboundRuleVersion === 2 || verifiedParticipation(s,joint,stamp)) &&
        (previousRules || recoveryEvidence(s.recovery,s.code,'399317')) &&
        /^BK\d{4,6}$/.test(s.code) && s.earlyStabilized === true && Number.isSafeInteger(s.stabilizedAtMs) &&
        s.stabilizedAtMs > 0 && s.stabilizedAtMs < joint && s.marketConfirmedAtMs === joint &&
        (historical || Date.now() < s.validUntilMs)))).slice(0, 2) : [];
      if (!sectors.length) addText(parent, 'p', snapshot.candidateStatus || '本轮未筛出有充分依据的候选板块。');
      else addText(parent, 'h3', historical ? '当时入围的板块与股票' : '率先企稳的板块与领涨候选');
      sectors.forEach(function (sector) {
        addText(parent, 'strong', sector.name).className = 'radar-sector-badge';
        if (present(sector.reason)) addText(parent, 'p', sector.reason).className = 'radar-sector-note';
        if (present(sector.recovery?.summary)) addText(parent, 'p', '板块对大盘 · ' + sector.recovery.summary).className = 'radar-sector-note';
        const stocks = (Array.isArray(snapshot.stocks) ? snapshot.stocks : []).filter(s =>
          s && s.sector === sector.name && present(s.name) && /^[0-9]{6}$/.test(s.code) && (legacy ||
          (s.sectorCode === sector.code && s.leaderQualified === true && verifiedRanks(s.leaderEvidence) &&
            (previousRules || (recoveryEvidence(s.recovery,s.code,sector.code) &&
              ['ranked','observed','missing'].includes(s.leaderEvidence.turnoverState))) &&
            (historical || (Date.now() < s.validUntilMs && Date.now() < s.leaderEvidence.validUntilMs)) &&
            validPayoff(s.payoff) && s.payoff.qualified === true && s.activityScreen && s.activityScreen.state === 'pass'))).slice(0, 2);
        if (!stocks.length) addText(parent, 'p', '本轮样本中暂无同时满足领涨、量能和买入空间条件的个股。');
        else {
          const list = document.createElement('ul');
          list.className = 'radar-stock-list';
          stocks.forEach(s => renderRadarStock(list, s));
          if (view === 'radar' && snapshot.reboundRuleVersion === 4) stocks.forEach(s => {
            poolMatches.push({code:s.code, sectorCode:sector.code, priorThrough:sector.priorThrough,
              until:Math.min(expiry, sector.validUntilMs, sector.participation.validUntilMs,
                s.validUntilMs, s.leaderEvidence.validUntilMs)});
          });
          parent.appendChild(list);
        }
      });
    }
    if (view === 'radar') window.PickPool.setRadar(stamp, poolMatches);
    if (present(snapshot.asOf)) addText(parent, 'p', '行情截至 ' + dateText(snapshot.asOf)).className = 'radar-stamp';
    if (present(snapshot.coverage)) {
      const details = document.createElement('details');
      details.className = 'report-detail';
      addText(details, 'summary', '数据范围与筛选条件');
      addText(details, 'p', snapshot.coverage);
      parent.appendChild(details);
    }
    if (historical) return;
    const timer = view === 'report' ? reportExpiryTimer : radarExpiryTimer;
    clearTimeout(timer);
    if (valid) {
      const handle = setTimeout(() => { if (parent.isConnected) renderRadar(parent, snapshot, view); }, expiry - Date.now() + 1);
      if (view === 'report') reportExpiryTimer = handle;
      else radarExpiryTimer = handle;
    }
  }

  function marketAlertSettingsChanged(message) {
    const check = id('marketAlerts');
    try {
      const pref = JSON.parse(window.AndroidHost.marketAlertSettings());
      check.checked = Boolean(pref.enabled);
      check.disabled = false;
      id('radarAlertStatus').textContent = present(message) ? message : pref.enabled && !pref.permitted ? '通知权限未开启，请在系统设置中允许择时笺发送通知。'
        : pref.enabled && !pref.scheduled ? '后台检查尚未排上，可关闭后重新开启。'
        : pref.enabled ? '已开启。盘中后台约每 15 分钟检查一次，系统省电可能延迟通知。'
        : '大盘走弱或反弹确认时发送通知。行情筛选在手机完成，不消耗 GPT 额度。';
    } catch (error) {
      check.checked = false; check.disabled = true;
      id('radarAlertStatus').textContent = '当前无法读取手机通知设置。';
    }
  }

  function marketRadarResult(snapshot, error) {
    radarLoading = false;
    id('radarRefresh').disabled = false;
    clearTimeout(radarExpiryTimer);
    if (page !== 'radar' || document.hidden) return;
    const box = id('radarSnapshot');
    box.textContent = '';
    box.hidden = !snapshot || Boolean(error);
    if (box.hidden) {
      window.PickPool.setRadar(0, []);
      id('radarStatus').textContent = present(error) ? error : '未取得行情，请稍后刷新。';
      try {
        const previous = JSON.parse(window.AndroidHost.marketRadarCached());
        if (previous && present(previous.asOf) && present(previous.market)) {
          box.hidden = false;
          addText(box, 'h2', '上次行情，仅供回看');
          addText(box, 'p', previous.market);
          addText(box, 'p', dateText(previous.asOf)).className = 'radar-stamp';
        }
      } catch (unavailable) {}
    } else {
      id('radarStatus').textContent = '本页打开时每分钟刷新。';
      renderRadar(box, snapshot, 'radar');
    }
    clearTimeout(radarRefreshTimer);
    if (page === 'radar' && !document.hidden) radarRefreshTimer = setTimeout(refreshRadar, 60000);
  }

  function refreshRadar() {
    if (page !== 'radar' || radarLoading) return;
    clearTimeout(radarRefreshTimer);
    radarLoading = true;
    id('radarRefresh').disabled = true;
    id('radarSnapshot').hidden = true;
    window.PickPool.setRadar(0, []);
    id('radarStatus').textContent = '正在核对沪深分时与市场涨跌家数…';
    try { window.AndroidHost.marketRadarRefresh(); }
    catch (error) { marketRadarResult(null, '未能查询手机行情，请重试。'); }
  }

  function syncTabs() {
    const activeTab = (page === 'order' || page === 'result') ? 'tabOrder'
      : page === 'journal' ? 'tabJournal'
      : page === 'radar' ? (marketCenterMode ? 'tabPicks' : 'tabRadar') : '';
    ['tabOrder', 'tabPicks', 'tabRadar', 'tabJournal'].forEach(function (tabId) {
      const el = id(tabId);
      if (!el) return;
      if (tabId === activeTab) el.setAttribute('aria-current', 'page');
      else el.removeAttribute('aria-current');
    });
    const ctx = id('headerContext');
    if (ctx) {
      const names = {
        order: '核对委托', result: '委托诊断', rules: '系统设置', guide: '规则手册',
        journal: '交易复盘', radar: marketCenterMode ? '选股中心' : '盘中大盘'
      };
      ctx.textContent = names[page] || '';
      ctx.hidden = !names[page];
    }
  }

  function renderRadarVisuals(parent, marketText) {
    const sh = marketText.match(/上证\s*([+-]?\d+\.\d+)%/);
    const sz = marketText.match(/深成\s*([+-]?\d+\.\d+)%/);
    const br = marketText.match(/上涨\s*(\d+)\s*家、下跌\s*(\d+)\s*家、平盘\s*(\d+)\s*家/);
    if (!sh && !sz && !br) return;
    const strip = document.createElement('div');
    strip.className = 'radar-visual-box';
    if (sh || sz) {
      const kpis = document.createElement('div');
      kpis.className = 'radar-kpis';
      [['上证指数', sh && Number(sh[1])], ['深证成指', sz && Number(sz[1])]].forEach(function (pair) {
        if (!Number.isFinite(pair[1])) return;
        const tile = document.createElement('div');
        tile.className = 'radar-kpi ' + (pair[1] > 0 ? 'kpi-up' : pair[1] < 0 ? 'kpi-down' : 'kpi-flat');
        addText(tile, 'small', pair[0]);
        addText(tile, 'strong', (pair[1] > 0 ? '+' : '') + pair[1].toFixed(2) + '%');
        kpis.appendChild(tile);
      });
      strip.appendChild(kpis);
    }
    if (br) {
      const up = Number(br[1]), down = Number(br[2]), flat = Number(br[3]);
      const sum = up + down + flat;
      if (sum > 0) {
        const meter = document.createElement('div');
        meter.className = 'breadth-meter';
        const labels = document.createElement('div');
        labels.className = 'breadth-labels';
        addText(labels, 'span', '涨 ' + up).className = 'txt-up';
        addText(labels, 'span', '平 ' + flat);
        addText(labels, 'span', '跌 ' + down).className = 'txt-down';
        const bar = document.createElement('div');
        bar.className = 'breadth-bar';
        const segUp = document.createElement('span');
        segUp.className = 'seg-up';
        segUp.style.width = (100 * up / sum).toFixed(1) + '%';
        const segFlat = document.createElement('span');
        segFlat.className = 'seg-flat';
        segFlat.style.width = (100 * flat / sum).toFixed(1) + '%';
        const segDown = document.createElement('span');
        segDown.className = 'seg-down';
        segDown.style.width = (100 * down / sum).toFixed(1) + '%';
        bar.appendChild(segUp);
        bar.appendChild(segFlat);
        bar.appendChild(segDown);
        meter.appendChild(labels);
        meter.appendChild(bar);
        strip.appendChild(meter);

        const activePairs = Math.max(1, up + down);
        const upRatio = up / activePairs;
        const shVal = sh ? Number(sh[1]) : NaN, szVal = sz ? Number(sz[1]) : NaN;
        const idxAvg = Number.isFinite(shVal) && Number.isFinite(szVal) ? (shVal + szVal) / 2
          : Number.isFinite(shVal) ? shVal : Number.isFinite(szVal) ? szVal : 0;
        const temp = Math.round(Math.max(0, Math.min(100, upRatio * 82 + 9 + Math.max(-12, Math.min(12, idxAvg * 5)))));
        let stage = '震荡分化', capGuide = '总仓 ≤5成 · 去弱留强', tone = 'temp-neutral';
        if (temp < 25) { stage = '冰点防守'; capGuide = '总仓 ≤2成 · 多看少动'; tone = 'temp-cold'; }
        else if (temp < 42) { stage = '偏冷谨慎'; capGuide = '总仓 ≤3成 · 严控回撤'; tone = 'temp-cold'; }
        else if (temp >= 83) { stage = '普涨高潮'; capGuide = '勿追高 · 防冲高兑现'; tone = 'temp-hot'; }
        else if (temp >= 62) { stage = '回暖活跃'; capGuide = '顺势 5–7成 · 聚焦主线'; tone = 'temp-warm'; }
        const thermo = document.createElement('div');
        thermo.className = 'sentiment-bar-row';
        addText(thermo, 'span', '情绪温度 ' + temp + '℃ · ' + stage).className = 'sentiment-pill ' + tone;
        addText(thermo, 'small', capGuide).className = 'sentiment-guide';
        strip.appendChild(thermo);
      }
    }
    parent.appendChild(strip);
  }

  function openMarketView(center) {
    const alreadyInMarket = page === 'radar';
    if (alreadyInMarket && marketCenterMode === Boolean(center)) {
      window.scrollTo(0, 0);
      return;
    }
    marketCenterMode = Boolean(center);
    id('radarTitle').textContent = center ? '选股中心' : '盘中大盘';
    id('radarRefresh').hidden = center;
    id('radarLiveArea').hidden = center;
    id('discoveryCard').hidden = !center;
    id('poolRefresh').hidden = center;
    if (id('radarAlertCard')) id('radarAlertCard').hidden = center;
    goTo('radar', true);
    window.PickPool.open(center);
    if (!center) marketAlertSettingsChanged();
    if (!alreadyInMarket) refreshRadar();
  }

  function openMarketRadar() { openMarketView(false); }

  function realizedText(perf) {
    if (!perf) return '尚无可核算的券商记录。可在设置中导入带有含费盈亏字段的交割单。';
    if (perf.coverage && perf.coverage.rangeState !== 'covered' && !(perf.activity?.sellFills > 0) && !(perf.coveredFills > 0)) {
      return '当前资料中暂无可核算的卖出成交。';
    }
    const totals = Number.isInteger(perf.sellFills) ? '共 ' + perf.sellFills + ' 笔卖出' : '卖出笔数待核对';
    if (!Number.isInteger(perf.coveredFills) || perf.coveredFills === 0 || !Number.isFinite(perf.netYuan)) {
      return totals + '，可核算 0 笔。' + (perf.basis || '现有明细不足以确定含费净盈亏。');
    }
    const amount = perf.netYuan.toLocaleString('zh-CN', {minimumFractionDigits: 2, maximumFractionDigits: 2});
    return '已核算卖出合计 ' + amount + ' 元。' + totals + '，其中 ' + perf.coveredFills + ' 笔有含费依据。'
      + '未平仓持股的浮动盈亏另计。';
  }

  let journalBefore = 0;
  let journalPeriod = 'all';
  let journalOffset = 0;
  let journalSeq = 0;
  let journalPending = null;
  let refreshMarkedSummary = false;
  let accountChangedDuringLoad = false;
  let lastJournalOverview = null;
  let lastJournalActivity = null;
  let lastJournalSummary = null;
  let lastJournalFirstItems = [];
  let detailMetric = '', detailPage = 0, detailSeq = 0, detailRequest = 0;
  let tradeOffsets = [0], tradeResult = null, tradeGeneration = null, tradeError = '';
  let decisionPages = [], decisionMore = false, decisionPageError = false;
  let journalAiSeq = 0;
  let journalAiInflight = null;
  const journalAiCache = new Map();

  function pad2(n) { return n < 10 ? '0' + n : String(n); }

  function formatUtcDate(d) {
    return d.getUTCFullYear() + '-' + pad2(d.getUTCMonth() + 1) + '-' + pad2(d.getUTCDate());
  }

  function shanghaiDateOf(stamp) {
    if (!present(stamp)) return '';
    if (/^\d{4}-\d{2}-\d{2}$/.test(stamp.trim())) return stamp.trim();
    const ms = Date.parse(stamp);
    if (!Number.isNaN(ms)) return formatUtcDate(new Date(ms + 8 * 3600000));
    return /^\d{4}-\d{2}-\d{2}/.test(stamp) ? stamp.slice(0, 10) : '';
  }

  function currentJournalRange() {
    if (journalPeriod === 'all') {
      return {mode:'all', offset:0, from:'', to:'', label:'全部历史记录', shortTitle:'全部'};
    }
    const nowSh = new Date(Date.now() + 8 * 3600000);
    const base = new Date(Date.UTC(nowSh.getUTCFullYear(), nowSh.getUTCMonth(), nowSh.getUTCDate()));
    const weekdays = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
    if (journalPeriod === 'day') {
      base.setUTCDate(base.getUTCDate() + journalOffset);
      const day = formatUtcDate(base);
      const tag = journalOffset === 0 ? '今日' : journalOffset === -1 ? '昨日' : day;
      return {
        mode:'day', offset:journalOffset, from:day, to:day,
        label: day + ' · ' + weekdays[base.getUTCDay()] + (journalOffset === 0 ? '（今日）' : journalOffset === -1 ? '（昨日）' : ''),
        shortTitle: tag
      };
    }
    if (journalPeriod === 'week') {
      const dow = base.getUTCDay() || 7; // Monday=1 .. Sunday=7
      const mon = new Date(base.getTime());
      mon.setUTCDate(base.getUTCDate() - (dow - 1) + journalOffset * 7);
      const sun = new Date(mon.getTime());
      sun.setUTCDate(mon.getUTCDate() + 6);
      const from = formatUtcDate(mon), to = formatUtcDate(sun);
      const tag = journalOffset === 0 ? '本周' : journalOffset === -1 ? '上周' : '该周';
      return {
        mode:'week', offset:journalOffset, from, to,
        label: from + ' 至 ' + to + (journalOffset === 0 ? '（本周）' : journalOffset === -1 ? '（上周）' : ''),
        shortTitle: tag
      };
    }
    const first = new Date(Date.UTC(base.getUTCFullYear(), base.getUTCMonth() + journalOffset, 1));
    const last = new Date(Date.UTC(first.getUTCFullYear(), first.getUTCMonth() + 1, 0));
    const from = formatUtcDate(first), to = formatUtcDate(last);
    const ym = first.getUTCFullYear() + ' 年 ' + (first.getUTCMonth() + 1) + ' 月';
    const tag = journalOffset === 0 ? '本月' : journalOffset === -1 ? '上月' : ym;
    return {
      mode:'month', offset:journalOffset, from, to,
      label: ym + (journalOffset === 0 ? '（本月）' : journalOffset === -1 ? '（上月）' : ''),
      shortTitle: tag
    };
  }

  function renderJournalPeriodBar(range) {
    const tabs = id('journalPeriodTabs');
    if (tabs) {
      tabs.querySelectorAll('button[data-period]').forEach(function (btn) {
        btn.setAttribute('aria-pressed', String(btn.dataset.period === range.mode));
      });
    }
    const nav = id('journalPeriodNav');
    if (nav) {
      nav.hidden = range.mode === 'all';
      if (!nav.hidden) {
        const unit = range.mode === 'day' ? '天' : range.mode === 'week' ? '周' : '月';
        id('journalPrevPeriod').textContent = '‹ 上一' + unit;
        id('journalNextPeriod').textContent = '下一' + unit + ' ›';
        id('journalNextPeriod').disabled = range.offset >= 0;
        id('journalRangeLabel').textContent = range.label;
        id('journalResetPeriod').hidden = range.offset === 0;
        id('journalResetPeriod').textContent = range.mode === 'day' ? '回到今日' : range.mode === 'week' ? '回到本周' : '回到本月';
      }
    }
    const profitTitle = id('journalProfitTitle');
    if (profitTitle) {
      profitTitle.textContent = range.mode === 'all' ? '全部已实现净盈亏' : range.shortTitle + '已实现净盈亏';
    }
    const coachTitle = id('journalCoachTitle');
    if (coachTitle) {
      coachTitle.textContent = (range.mode === 'all' ? '累计' : range.shortTitle) + '操作分析与修正建议';
    }
    const aiBtn = id('journalAiBtn');
    if (aiBtn && !journalAiInflight) {
      aiBtn.textContent = '请 GPT 深度复盘' + (range.mode === 'all' ? '全部' : range.shortTitle) + '操作';
    }
  }

  function renderJournalStats(range) {
    const box = id('journalPeriodStats');
    box.replaceChildren();
    const s = lastJournalSummary, a = lastJournalActivity;
    const coverage = lastJournalOverview?.coverage;
    const source = coverage?.label || a?.source;
    const note = id('journalCoverage');
    const extraFlows = coverage?.kind === 'tzzb' && Number.isInteger(coverage.flowCount)
      ? ['原始流水 ' + coverage.flowCount + ' 条', coverage.repoFlows && ('回购相关 ' + coverage.repoFlows + ' 条'),
        coverage.dividendFlows && ('派息 ' + coverage.dividendFlows + ' 条'), coverage.otherFlows && ('其他 ' + coverage.otherFlows + ' 条')]
          .filter(Boolean).join('，') : '';
    note.textContent = [source && ('成交来源　' + source), coverage?.lastFlowDay && ('最近实际流水 ' + coverage.lastFlowDay),
      coverage?.queriedTo && ('已查询至 ' + coverage.queriedTo), extraFlows, coverage?.detail].filter(Boolean).join(' · ');
    note.hidden = !note.textContent;
    box.hidden = false;
    function cell(metric, label, main, sub) {
      const item = document.createElement('button');
      item.type = 'button';
      item.dataset.metric = metric;
      item.setAttribute('aria-controls', 'journalMetricDetail');
      item.setAttribute('aria-expanded', String(detailMetric === metric));
      item.className = 'journal-kpi';
      addText(item, 'small', label);
      addText(item, 'strong', main);
      if (sub) addText(item, 'span', sub);
      box.appendChild(item);
    }
    const countAvailable = a && Number.isInteger(a.buyFills) && Number.isInteger(a.sellFills);
    const fills = countAvailable ? a.buyFills + a.sellFills : null;
    if (countAvailable && (fills > 0 || coverage?.rangeState === 'covered')) {
      cell('fills', '实际买卖笔数', fills + ' 笔', 'A 股买入 ' + a.buyFills + ' 笔 · 卖出 ' + a.sellFills + ' 笔');
    } else {
      const empty = coverage?.rangeState === 'awaitingFlows'
        ? (range.mode === 'day' ? '尚无当日流水' : '尚无本期流水') : '暂无成交数据';
      cell('fills', '实际买卖笔数', empty, coverage?.rangeState === 'unqueried' ? '该区间尚未同步' : '');
    }
    const fmtYuan = v => v >= 1e4 ? (v / 1e4).toFixed(2) + ' 万元' : v.toLocaleString('zh-CN', {maximumFractionDigits:2}) + ' 元';
    const hasAmounts = (fills > 0 || coverage?.rangeState === 'covered') && Number.isFinite(a?.buyYuan) && Number.isFinite(a?.sellYuan);
    cell('money', '买卖成交额', hasAmounts ? '买 ' + fmtYuan(a.buyYuan) : '暂无成交金额', hasAmounts ? '卖 ' + fmtYuan(a.sellYuan) : '');
    const hasSummary = s && Number.isInteger(s.total);
    cell('advice', '委托建议', hasSummary ? '本机核对 ' + s.total + ' 笔' : '笔数待核',
      hasSummary ? '买入意图 ' + (s.buyCount || 0) + ' · 卖出意图 ' + (s.sellCount || 0) : '');
    cell('execution', '建议执行跟踪', hasSummary ? '标记成交 ' + (s.executedCount || 0) + ' 笔' : '笔数待核',
      hasSummary ? '含部分成交 · 未成 ' + (s.skippedCount || 0) + ' · 待核 ' + (s.pendingCount || 0) : '');
  }

  const detailNames = {fills:'实际买卖明细', money:'逐笔成交额', advice:'本机核对的委托建议', execution:'建议执行标记明细'};
  function isTradeDetail() { return detailMetric === 'fills' || detailMetric === 'money'; }

  function closeJournalDetail() {
    if (detailRequest) window.AndroidHost?.cancelJournalTrades?.(detailRequest);
    detailMetric = ''; detailPage = 0; detailRequest = 0;
    tradeOffsets = [0]; tradeResult = null; tradeGeneration = null; tradeError = '';
    id('journalMetricDetail').hidden = true;
    id('journalDetailRows').replaceChildren();
    for (const b of id('journalPeriodStats').children) b.setAttribute('aria-expanded', 'false');
  }

  function loadJournalTrades() {
    if (!isTradeDetail() || detailRequest) return;
    const range = currentJournalRange();
    tradeError = '';
    tradeResult = null;
    if (typeof window.AndroidHost?.requestJournalTrades !== 'function') {
      // Older clients have only a capped preview from their period summary.
      const items = Array.isArray(lastJournalOverview?.trades) ? lastJournalOverview.trades : [];
      tradeResult = {items, preview:true, more:false};
      renderJournalDetail();
      return;
    }
    detailRequest = ++detailSeq;
    renderJournalDetail();
    try { window.AndroidHost.requestJournalTrades(range.from, range.to, tradeOffsets[detailPage], detailRequest); }
    catch (_) { journalTradesResult(detailRequest, null, '读取成交明细失败，请重试。'); }
  }

  function journalTradesResult(requestId, data, error) {
    if (!detailRequest || requestId !== detailRequest || page !== 'journal' || !isTradeDetail()) return;
    detailRequest = 0;
    if (error || !Array.isArray(data?.items) || (data.more && !(Number.isInteger(data.nextOffset) && data.nextOffset > tradeOffsets[detailPage]))) {
      tradeError = '读取成交明细失败，请重试。';
    } else if ((tradeGeneration !== null && tradeGeneration !== data.generation) ||
               (Number.isInteger(lastJournalOverview?.generation) && lastJournalOverview.generation !== data.generation)) {
      // Re-read the summary as well as the rows after the active snapshot changes.
      refreshJournalData();
      return;
    } else {
      tradeGeneration = data.generation ?? null;
      tradeResult = data;
      if (data.more) tradeOffsets[detailPage + 1] = data.nextOffset;
    }
    renderJournalDetail();
  }

  function renderJournalDetail() {
    if (!detailMetric) return;
    const panel = id('journalMetricDetail'), box = id('journalDetailRows'), next = id('journalDetailNext');
    panel.hidden = false;
    id('journalDetailTitle').textContent = detailNames[detailMetric];
    for (const b of id('journalPeriodStats').children) b.setAttribute('aria-expanded', String(b.dataset.metric === detailMetric));
    const trade = isTradeDetail();
    const rows = trade ? tradeResult?.items : decisionPages[detailPage];
    const waiting = trade ? !!detailRequest : !rows && !!journalPending;
    const failed = trade ? !!tradeError : !rows && decisionPageError;
    id('journalDetailPrev').hidden = detailPage === 0;
    id('journalDetailPrev').disabled = waiting;
    next.hidden = !failed && (trade ? !tradeResult?.more : !rows || (!decisionMore && detailPage + 1 >= decisionPages.length));
    next.textContent = failed ? '重试' : '下一页';
    next.disabled = waiting || (!trade && !!journalPending && !decisionPages[detailPage + 1]);
    const content = document.createDocumentFragment();
    for (const row of rows || []) {
      const entry = document.createElement('div');
      entry.className = 'period-trade-row';
      const stock = [row.name, row.code, row.side].filter(Boolean).join(' · ');
      addText(entry, 'strong', stock || '证券待核');
      if (trade) {
        addText(entry, 'small', [row.date, row.time].filter(Boolean).join(' '));
        const amount = Number.isFinite(row.amountYuan) ? row.amountYuan
          : Number.isFinite(row.price) && Number.isFinite(row.qty) ? row.price * row.qty : null;
        const quantity = row.qty + ' 股 × ' + row.price + ' 元';
        const value = Number.isFinite(amount) ? amount.toLocaleString('zh-CN', {minimumFractionDigits:2,maximumFractionDigits:2}) + ' 元' : '待核';
        addText(entry, 'span', detailMetric === 'money' ? '成交额 ' + value + ' · ' + quantity : quantity + ' · 成交额 ' + value);
      } else {
        addText(entry, 'small', dateText(row.at));
        const verdict = row.strategy?.decision || row.title;
        const outcome = ['手动标记 ' + (row.execution || '待核对'),
          Number.isInteger(row.fillShares) && row.fillShares > 0 ? '实成 ' + row.fillShares + ' 股' : '',
          executionLabel(row)].filter(Boolean).join(' · ');
        const order = [Number.isFinite(row.quantity) ? '拟委托 ' + row.quantity + ' 股' : '',
          Number.isFinite(row.price) ? row.price + ' 元' : '', Number.isInteger(row.strategy?.shares) ? '建议 ' + row.strategy.shares + ' 股' : ''].filter(Boolean).join(' · ');
        addText(entry, 'span', (detailMetric === 'execution' ? [outcome, verdict, order] : [verdict, order, outcome]).filter(Boolean).join(' · '));
      }
      content.appendChild(entry);
    }
    box.replaceChildren(content);
    const status = id('journalDetailStatus');
    if (waiting) status.textContent = '正在读取明细…';
    else if (failed) status.textContent = tradeError || '读取本机委托明细失败，请重试。';
    else if (!rows?.length) status.textContent = trade ? '当前来源在所选期间暂无已记录的 A 股成交。' : '所选期间没有已保存的本机委托建议。';
    else if (tradeResult?.preview && trade) status.textContent = '当前版本可显示的最近成交 ' + rows.length + ' 笔。';
    else status.textContent = '第 ' + (detailPage + 1) + ' 页 · 本页 ' + rows.length + ' 笔';
  }

  id('journalPeriodStats').addEventListener('click', event => {
    const button = event.target.closest('button[data-metric]');
    if (!button) return;
    const same = detailMetric === button.dataset.metric;
    closeJournalDetail();
    if (same) return;
    detailMetric = button.dataset.metric;
    if (isTradeDetail()) loadJournalTrades();
    else renderJournalDetail();
  });
  id('journalDetailClose').addEventListener('click', () => {
    const button = id('journalPeriodStats').querySelector('[aria-expanded="true"]');
    closeJournalDetail();
    button?.focus();
  });
  id('journalDetailPrev').addEventListener('click', () => {
    if (detailPage === 0 || detailRequest) return;
    detailPage--;
    if (isTradeDetail()) loadJournalTrades();
    else renderJournalDetail();
  });
  id('journalDetailNext').addEventListener('click', () => {
    if (isTradeDetail()) {
      if (!tradeError && !tradeResult?.more) return;
      if (!tradeError) detailPage++;
      loadJournalTrades();
      return;
    }
    if (journalPending && !decisionPages[detailPage + 1]) return;
    if (decisionPages[detailPage]) detailPage++;
    if (!decisionPages[detailPage] && decisionMore) loadJournalPage();
    renderJournalDetail();
  });

  function executionCheck(row) {
    const st = row?.strategy, state = row?.execution;
    const trade = state === '已成交' || state === '部分成交';
    const shares = value => Number.isSafeInteger(value) && value >= 0 && value <= 2147483647 ? value : -1;
    const advised = shares(st?.shares), ceiling = shares(st?.upperBoundShares), actual = shares(row?.fillShares);
    const hold = advised === 0 || /暂缓|暂停|排除|等待/.test(st?.decision || row?.title || '');
    if (hold && trade) return 'ignoredHold';
    if (hold && state === '未成交') return 'disciplinedSkip';
    if (!trade) return 'unassessed';
    if (actual > 0 && ((advised >= 0 && actual > advised) || (ceiling >= 0 && actual > ceiling))) return 'overLimit';
    if (actual <= 0 || advised <= 0 || !['买入', '卖出'].includes(row.side)) return 'unverifiedExecution';
    const ready = row.side === '买入' ? st.buyReady : st.sellReady;
    if (st.expired === true || ready === false || row.fillTiming === 'miss') return 'invalidTiming';
    return ready === true && row.fillTiming === 'confirmed' ? 'executedOk' : 'unverifiedExecution';
  }

  function executionLabel(row) {
    const labels = {overLimit:'实际股数超过建议上限', invalidTiming:'成交时机不符',
      unverifiedExecution:'股数、建议或时机待核', executedOk:'股数与时机已核符合', ignoredHold:'暂缓时仍成交', disciplinedSkip:'按暂缓建议未成交'};
    return labels[executionCheck(row)] || '';
  }

  function fallbackLocalCoach(range, overview, items, summary) {
    const scope = range.mode === 'day' ? '本日' : range.mode === 'week' ? '本周' : range.mode === 'month' ? '本月' : '累计';
    const act = overview && overview.activity;
    const beh = overview && overview.behavior;
    const buyFills = act ? (act.buyFills || 0) : 0, sellFills = act ? (act.sellFills || 0) : 0;
    const totalFills = buyFills + sellFills;
    const list = Array.isArray(items) ? items : [];
    let decisionTotal = list.length, ignored = 0, skipped = 0, executedOk = 0, pending = 0, overLimit = 0, invalidTiming = 0, unverified = 0;
    if (summary && Number.isInteger(summary.ignoredHold)) {
      decisionTotal = summary.total || 0;
      ignored = summary.ignoredHold || 0;
      skipped = summary.disciplinedSkip || 0;
      const verified = Number.isInteger(summary.unverifiedExecution);
      executedOk = verified ? summary.executedOk || 0 : 0;
      unverified = verified ? summary.unverifiedExecution : summary.executedOk || 0;
      overLimit = summary.overLimit || 0;
      invalidTiming = summary.invalidTiming || 0;
      pending = summary.pendingCount || 0;
    } else {
      for (const d of list) {
        switch (executionCheck(d)) {
          case 'ignoredHold': ignored++; break;
          case 'disciplinedSkip': skipped++; break;
          case 'executedOk': executedOk++; break;
          case 'unverifiedExecution': unverified++; break;
          case 'overLimit': overLimit++; break;
          case 'invalidTiming': invalidTiming++; break;
        }
        if (!d?.execution || d.execution === '待核对') pending++;
      }
    }
    const judged = ignored + skipped + executedOk + overLimit + invalidTiming;
    const disciplinePct = judged > 0 ? Math.round(100 * (skipped + executedOk) / judged) : null;
    const covered = overview && Number.isInteger(overview.coveredFills) ? overview.coveredFills : 0;
    const gp = overview && Number.isFinite(overview.grossProfitYuan) ? overview.grossProfitYuan : 0;
    const gl = overview && Number.isFinite(overview.grossLossYuan) ? overview.grossLossYuan : 0;
    const pf = beh && Number.isFinite(beh.profitFactor) ? beh.profitFactor : (covered > 0 && gl > 1e-6 ? Number((gp / gl).toFixed(2)) : null);
    const exp = beh && Number.isFinite(beh.expectancyYuan) ? beh.expectancyYuan
      : (covered > 0 && overview && Number.isFinite(overview.netYuan) ? Number((overview.netYuan / covered).toFixed(2)) : null);
    const curStreak = beh ? (beh.currentLossStreak || 0) : 0;
    const maxStreak = beh ? (beh.maxLossStreak || 0) : 0;
    const findings = [], corrections = [];
    let level = 'good';
    if (totalFills === 0 && decisionTotal === 0) {
      return {
        scope, level:'neutral', headline: scope + '暂无可分析的操作记录', findings, corrections
      };
    }
    if (ignored > 0) {
      level = 'alert';
      findings.push('有 ' + ignored + ' 笔建议暂缓（0 股）的委托仍实际执行下单，存在逆纪律强行操作。');
      corrections.push('修正知行不一：凡遇大盘走弱、盈亏比不足 2∶1 或非确认时段红灯，立即撤单等待下一确认点。');
    }
    if (skipped > 0) findings.push('按纪律放弃了 ' + skipped + ' 笔条件不足的计划单，避免了冲动试错。');
    if (overLimit || invalidTiming) {
      level = 'alert';
      if (overLimit) findings.push(overLimit + ' 笔实际成交股数超过当时建议上限。');
      if (invalidTiming) findings.push(invalidTiming + ' 笔在原建议有效时机以外成交。');
    }
    if (unverified) findings.push(unverified + ' 笔已标成交，股数、建议或有效时机待核，已排除在纪律比例之外。');
    if (beh?.uncertainSequenceDays > 0) findings.push(beh.uncertainSequenceDays + ' 天的同日部分成交先后待核，补仓、追回与连亏只计可确认部分。');
    const over = (range.mode === 'day' && totalFills >= 4) || (range.mode === 'week' && totalFills >= 10);
    if (totalFills > 0) {
      if (over && level !== 'alert') level = 'warn';
      findings.push(scope + '共成交 ' + totalFills + ' 笔（买 ' + buyFills + ' / 卖 ' + sellFills + '）。');
      if (over) corrections.push('控制出击频次：单日新开仓不超过 1 笔，减少盘中频繁换股与随意做 T。');
    } else if (decisionTotal > 0) {
      findings.push(scope + '共核对 ' + decisionTotal + ' 笔委托计划。');
    }
    if (curStreak >= 3 || maxStreak >= 3) {
      if (curStreak >= 3) level = 'alert';
      else if (level === 'good') level = 'warn';
      corrections.push('启动连亏熔断保护：连亏达 3 笔后，下一笔仓位与亏损预算强制减半或停手 1 日。');
    }
    if (overview && Number.isFinite(overview.netYuan) && covered > 0) {
      if (overview.netYuan < 0 && level === 'good') level = 'warn';
      findings.push(scope + '已核验卖出 ' + covered + ' 笔，净盈亏 ' +
        (overview.netYuan > 0 ? '+' : '') + overview.netYuan.toFixed(2) + ' 元。');
      if (overview.netYuan < 0) corrections.push('严控止损幅度：买入前用 5 日低点核算亏损预算，跌破失效位果断截断亏损，杜绝亏损补仓摊平。');
    }
    if (pending > 0) corrections.push('请将下方 ' + pending + ' 笔「待核对」记录标记为实际成交状态，以便持续跟踪执行纪律。');
    if (!corrections.length && judged > 0 && level === 'good') {
      corrections.push('保持现有节奏：先在选股中心筛选 VCP口袋支点与多头缩量回踩标的，盘中等企稳再分步执行。');
    }
    let tiltState = (curStreak >= 3 || ignored >= 2) ? 'tilt' : (ignored === 1 || overLimit || invalidTiming || over || maxStreak >= 3) ? 'caution' : 'calm';
    if (tiltState === 'calm' && judged === 0 && level === 'good') {
      tiltState = 'unknown';
      level = 'neutral';
    }
    const tiltLabel = tiltState === 'tilt' ? '上头预警·建议熔断'
      : tiltState === 'caution' ? '轻度急躁·注意节奏'
      : tiltState === 'unknown' ? '证据不足' : '冷静受控';
    const headline = level === 'neutral' ? scope + '成交与委托执行情况待核'
      : level === 'alert' ? scope + '存在逆纪律操作，需重点修正'
      : level === 'warn' ? scope + '节奏与盈亏比仍有优化空间' : scope + '操作纪律良好';
    return {
      scope, level, headline, findings, corrections,
      metrics: {tiltState, tiltLabel, disciplinePct, judgedCount: judged, profitFactor: pf, expectancyYuan: exp, currentLossStreak: curStreak, maxLossStreak: maxStreak, worstSlot: ''}
    };
  }

  function renderJournalCoach(range, diagnosis) {
    const body = id('journalCoachBody'), badge = id('journalCoachBadge'), tradesWrap = id('journalTradesWrap');
    if (!body || !badge || !tradesWrap) return;
    body.replaceChildren();
    tradesWrap.replaceChildren();
    const diag = Number.isInteger(diagnosis?.metrics?.judgedCount) ? diagnosis
      : fallbackLocalCoach(range, lastJournalOverview, lastJournalFirstItems, lastJournalSummary);

    const level = ['good', 'warn', 'alert', 'neutral'].includes(diag.level) ? diag.level : 'neutral';
    const badgeText = {good:'纪律良好', warn:'待优化', alert:'需纠偏', neutral:'待核实'}[level];
    badge.textContent = badgeText;
    badge.className = 'coach-badge coach-' + level;
    const card = id('journalCoachCard');
    if (card) card.className = 'card coach-card coach-card-' + level;
    addText(body, 'p', diag.headline || '').className = 'coach-headline';

    const m = diag.metrics;
    const hasCoachRecords = Boolean(
      (lastJournalActivity && (lastJournalActivity.buyFills + lastJournalActivity.sellFills > 0)) ||
      (lastJournalOverview && lastJournalOverview.coveredFills > 0) ||
      (lastJournalSummary && lastJournalSummary.total > 0) ||
      lastJournalFirstItems.length > 0
    );
    if (m && hasCoachRecords) {
      const strip = document.createElement('div');
      strip.className = 'coach-metrics-strip';
      if (present(m.tiltLabel)) {
        addText(strip, 'span', '心态 · ' + m.tiltLabel).className = 'coach-metric-pill tilt-' + (m.tiltState || 'calm');
      }
      if (Number.isFinite(m.disciplinePct) && m.judgedCount > 0) {
        addText(strip, 'span', '知行合一 ' + m.disciplinePct + '% · 已核 ' + m.judgedCount + ' 笔').className =
          'coach-metric-pill ' + (m.disciplinePct >= 80 ? 'pill-good' : m.disciplinePct < 60 ? 'pill-bad' : '');
      }
      if (Number.isFinite(m.profitFactor)) {
        addText(strip, 'span', '盈亏因子 ' + Number(m.profitFactor).toFixed(2)).className =
          'coach-metric-pill ' + (m.profitFactor >= 1.5 ? 'pill-good' : m.profitFactor < 1.0 ? 'pill-bad' : '');
      }
      if (Number.isFinite(m.expectancyYuan)) {
        const sign = m.expectancyYuan > 0 ? '+' : '';
        addText(strip, 'span', '单笔期望 ' + sign + Number(m.expectancyYuan).toFixed(1) + '元').className =
          'coach-metric-pill ' + (m.expectancyYuan > 0 ? 'pill-good' : m.expectancyYuan < 0 ? 'pill-bad' : '');
      }
      if (Number.isInteger(m.maxLossStreak) && m.maxLossStreak >= 2) {
        addText(strip, 'span', '连亏峰值 ' + m.maxLossStreak + '笔').className =
          'coach-metric-pill ' + (m.maxLossStreak >= 3 ? 'pill-bad' : '');
      }
      if (present(m.worstSlot)) {
        addText(strip, 'span', '薄弱时段 ' + m.worstSlot).className = 'coach-metric-pill pill-bad';
      }
      if (strip.children.length > 0) body.appendChild(strip);
    }

    const fList = Array.isArray(diag.findings) ? diag.findings : [];
    if (fList.length) {
      addText(body, 'h3', '操作复盘分析');
      const ul = document.createElement('ul');
      ul.className = 'coach-list';
      fList.forEach(item => addText(ul, 'li', item));
      body.appendChild(ul);
    }
    const cList = Array.isArray(diag.corrections) ? diag.corrections : [];
    if (cList.length) {
      addText(body, 'h3', '操作修正建议');
      const ol = document.createElement('ul');
      ol.className = 'coach-list coach-fixes';
      cList.forEach(item => addText(ol, 'li', item));
      body.appendChild(ol);
    }

    const trades = Array.isArray(lastJournalOverview?.trades) ? lastJournalOverview.trades : [];
    if (trades.length) {
      const det = document.createElement('details');
      det.className = 'sizing-details';
      const fills = (lastJournalActivity?.buyFills || 0) + (lastJournalActivity?.sellFills || 0);
      const detailCount = fills > trades.length ? '最近 ' + trades.length + ' 笔 / 共 ' + fills + ' 笔' : trades.length + ' 笔';
      addText(det, 'summary', '查看' + (range.mode === 'all' ? '近期' : range.shortTitle) + '成交明细（' + detailCount + '）');
      det.addEventListener('toggle', function fillTrades() {
        if (!det.open) return;
        det.removeEventListener('toggle', fillTrades);
        const list = document.createElement('div');
        list.className = 'period-trade-list';
        trades.forEach(function (t) {
          const row = document.createElement('div');
          row.className = 'period-trade-row';
          const left = [t.date, t.time, t.code, t.side].filter(Boolean).join(' ');
          const right = t.qty + '股 × ' + t.price + '元' + (t.netYuan ? '（净 ' + t.netYuan + ' 元）' : '');
          addText(row, 'span', left);
          addText(row, 'b', right);
          list.appendChild(row);
        });
        det.appendChild(list);
      });
      tradesWrap.appendChild(det);
    }

    renderJournalAiControls(range);
  }

  function journalRangeKey(range) { return range.mode + '|' + range.from + '|' + range.to; }

  function renderJournalAiControls(range) {
    const cacheKey = journalRangeKey(range);
    const aiBox = id('journalAiResult'), aiBtn = id('journalAiBtn'), aiStatus = id('journalAiStatus');
    const cachedAi = journalAiCache.get(cacheKey);
    const hasData = lastJournalOverview?.trades?.length > 0 || (lastJournalSummary && lastJournalSummary.total > 0) || lastJournalFirstItems.length > 0;
    if (aiBtn) {
      aiBtn.hidden = !hasData && range.mode !== 'all';
      aiBtn.disabled = Boolean(journalAiInflight);
      aiBtn.textContent = cachedAi ? '重新请 GPT 复盘' + (range.mode === 'all' ? '全部' : range.shortTitle) + '操作'
        : '请 GPT 深度复盘' + (range.mode === 'all' ? '全部' : range.shortTitle) + '操作';
    }
    if (aiStatus) {
      aiStatus.hidden = !journalAiInflight;
      aiStatus.textContent = journalAiInflight ? 'GPT 正在分析' + journalAiInflight.label + '的成交与委托记录…' : '';
    }
    renderJournalAiBox(aiBox, cachedAi);
  }

  function renderJournalAiBox(box, ai) {
    if (!box) return;
    box.replaceChildren();
    if (!ai) {
      box.hidden = true;
      return;
    }
    box.hidden = false;
    addText(box, 'h3', 'GPT 深度纠偏 · ' + ai.headline);
    addText(box, 'p', ai.diagnosis).className = 'coach-ai-diag';
    if (Array.isArray(ai.corrections) && ai.corrections.length) {
      const ul = document.createElement('ul');
      ul.className = 'coach-list coach-fixes';
      ai.corrections.forEach(c => addText(ul, 'li', c));
      box.appendChild(ul);
    }
    if (present(ai.nextRule)) {
      addText(box, 'p', '下阶段执行铁律：' + ai.nextRule).className = 'coach-next-rule';
    }
  }

  function requestJournalAiReview() {
    if (journalAiInflight || journalPending?.kind === 'first') return;
    readSetup();
    const status = id('journalAiStatus'), btn = id('journalAiBtn');
    if (!setup.hasKey) {
      status.textContent = '请先在右上角「设置」中填写 OpenAI API Key。';
      status.hidden = false;
      return;
    }
    if (typeof window.AndroidHost?.reviewJournalAi !== 'function') {
      status.textContent = '当前环境暂不支持手机直连复盘。';
      status.hidden = false;
      return;
    }
    const range = currentJournalRange();
    const reqId = ++journalAiSeq;
    journalAiInflight = {id:reqId, key:journalRangeKey(range), label:range.mode === 'all' ? '全部' : range.label};
    btn.disabled = true;
    status.textContent = 'GPT 正在结合' + (range.mode === 'all' ? '全部' : range.shortTitle) + '成交与委托记录诊断操作问题…';
    status.hidden = false;
    try {
      window.AndroidHost.reviewJournalAi(range.mode, range.from, range.to, range.label, reqId);
    } catch (e) {
      journalCoachAiResult(reqId, null, '未能发起 GPT 周期复盘，请重试。');
    }
  }

  function journalCoachAiResult(reqId, data, errMsg) {
    if (reqId !== journalAiInflight?.id) return;
    const key = journalAiInflight.key;
    journalAiInflight = null;
    const success = !errMsg && data && present(data.headline);
    if (success) journalAiCache.set(key, data);
    if (page !== 'journal' || journalPending?.kind === 'first') return;
    const range = currentJournalRange();
    renderJournalAiControls(range);
    if (!success && key === journalRangeKey(range)) {
      const status = id('journalAiStatus');
      status.textContent = present(errMsg) ? errMsg : '未取得有效的复盘建议，请重试。';
      status.hidden = false;
    }
  }

  function legacyOverview(range) {
    try {
      let parsed = null;
      if (range.mode !== 'all' && typeof window.AndroidHost.realizedOverviewRange === 'function') {
        const raw = window.AndroidHost.realizedOverviewRange(range.from, range.to);
        parsed = raw ? JSON.parse(raw) : null;
      } else if (range.mode === 'all') {
        const snapshot = window.AndroidHost.realizedOverview();
        parsed = snapshot ? JSON.parse(snapshot) : null;
        if (range.mode === 'all' && typeof window.AndroidHost.realizedOverviewRange === 'function') {
          try {
            const extra = JSON.parse(window.AndroidHost.realizedOverviewRange('', ''));
            if (extra) {
              parsed = {...extra, ...(parsed || {}), activity: extra.activity, behavior: extra.behavior, trades: extra.trades};
            }
          } catch (_) {}
        }
      }
      return parsed;
    } catch (_) { return null; }
  }

  function leaveJournal() {
    window.ScreenshotOutcomes?.reset();
    window.ExposureAttribution?.reset();
    closeJournalDetail();
    decisionPages = [];
    decisionMore = false;
    decisionPageError = false;
    if (journalPending && typeof window.AndroidHost?.cancelJournalPage === 'function') {
      window.AndroidHost.cancelJournalPage(journalPending.id);
    }
    journalPending = null;
    refreshMarkedSummary = false;
    accountChangedDuringLoad = false;
    window.AccountReview.reset();
  }

  function refreshJournalData() {
    leaveJournal();
    const range = currentJournalRange();
    window.ScreenshotOutcomes?.open(range.from,range.to);
    window.ExposureAttribution?.open(range.from,range.to);
    renderJournalPeriodBar(range);
    journalBefore = 0;
    lastJournalOverview = null;
    lastJournalActivity = null;
    lastJournalSummary = null;
    lastJournalFirstItems = [];
    id('journalRows').replaceChildren();
    id('journalPeriodStats').hidden = true;
    id('journalCoverage').hidden = true;
    id('journalCoachCard').hidden = true;
    id('journalListHeading').textContent = (range.mode === 'all' ? '全部' : range.shortTitle) + '委托记录';
    id('journalProfit').textContent = '正在读取本机成交记录…';
    id('journalMore').hidden = true;
    id('journalMore').textContent = '更早的建议';
    requestJournalPage('first');
  }

  function setJournalPeriod(mode, offset) {
    const period = ['day', 'week', 'month', 'all'].includes(mode) ? mode : 'all';
    const nextOffset = period === 'all' ? 0 : (Number.isInteger(offset) ? Math.min(0, offset) : 0);
    if (journalPeriod === period && journalOffset === nextOffset) return;
    journalPeriod = period;
    journalOffset = nextOffset;
    if (page === 'journal') refreshJournalData();
  }

  function openJournal() {
    if (page === 'journal') return;
    journalPeriod = 'all';
    journalOffset = 0;
    goTo('journal', true);
    refreshJournalData();
  }

  function fetchDecisionSlice(before, range) {
    if (typeof window.AndroidHost.decisionPageRange === 'function') {
      return JSON.parse(window.AndroidHost.decisionPageRange(before, range.from, range.to));
    }
    const raw = JSON.parse(window.AndroidHost.decisionPage(before));
    const all = range.mode === 'all' || (!range.from && !range.to);
    if (all && (before > 0 || Number.isInteger(raw.summary?.ignoredHold))) return raw;
    const summary = {total:0, buyCount:0, sellCount:0, executedCount:0, skippedCount:0, pendingCount:0,
      ignoredHold:0, disciplinedSkip:0, executedOk:0, overLimit:0, invalidTiming:0, unverifiedExecution:0};
    const matched = [];
    let cursor = before, hasMoreRaw = true;
    while (hasMoreRaw && (!before || matched.length < 16)) {
      const previousCursor = cursor;
      const batch = cursor === before ? raw : JSON.parse(window.AndroidHost.decisionPage(cursor));
      const rows = Array.isArray(batch.items) ? batch.items : [];
      if (!rows.length) break;
      for (const item of rows) {
        const d = shanghaiDateOf(item.at);
        if (all || (d && d >= range.from && d <= range.to)) {
          if (!all && matched.length < 16) matched.push(item);
          if (!before) {
            summary.total++;
            if (item.side === '买入') summary.buyCount++;
            if (item.side === '卖出') summary.sellCount++;
            if (item.execution === '已成交' || item.execution === '部分成交') summary.executedCount++;
            else if (item.execution === '未成交') summary.skippedCount++;
            else summary.pendingCount++;
            const decision = executionCheck(item);
            if (decision !== 'unassessed') summary[decision]++;
          }
        }
        cursor = item.id;
      }
      hasMoreRaw = Boolean(batch.more);
      if (cursor === previousCursor) break;
    }
    const out = all ? raw : {items: matched.slice(0, 15), more: matched.length > 15};
    if (!before) out.summary = summary;
    return out;
  }

  function loadJournalPage() {
    if (journalPending || page !== 'journal') return;
    if (!journalBefore) { refreshJournalData(); return; }
    requestJournalPage('more');
  }

  function requestJournalPage(kind) {
    const range = currentJournalRange();
    const before = kind === 'more' ? journalBefore : 0;
    const request = {id:++journalSeq, kind, range};
    journalPending = request;
    if (kind === 'more') decisionPageError = false;
    if (kind !== 'first') renderJournalDetail();
    id('journalMore').disabled = true;
    if (kind !== 'summary') id('journalMessage').textContent = kind === 'more' ? '正在读取更早的建议…' : '正在读取本机复盘…';
    try {
      if (typeof window.AndroidHost?.requestJournalPage === 'function') {
        window.AndroidHost.requestJournalPage(range.mode, range.from, range.to, range.label, before, request.id);
        return;
      }
      const data = {page:fetchDecisionSlice(before, range)};
      if (kind !== 'more') {
        data.overview = legacyOverview(range);
        if (typeof window.AndroidHost?.journalCoachLocal === 'function') {
          try { data.coach = JSON.parse(window.AndroidHost.journalCoachLocal(range.mode,range.from,range.to,range.label)); }
          catch (_) {}
        }
      }
      journalPageResult(request.id, data);
    } catch (_) { journalPageResult(request.id, null, true); }
  }

  function journalCard(entry, status) {
    const card = document.createElement('details');
    card.className = 'card';
    const head = addText(card, 'summary', [entry.name, entry.code, entry.side, entry.title].filter(present).join(' · '));
    const stamp = addText(head, 'small', dateText(entry.at) + ' · ' + entry.execution);
    function fillDetails() {
      if (!card.open) return;
      card.removeEventListener('toggle', fillDetails);
      const orderText = [entry.price != null ? entry.price + ' 元' : '', entry.quantity != null ? entry.quantity + ' 股' : ''].filter(Boolean).join(' · ');
      if (orderText) addText(card, 'p', '当时委托　' + orderText);
      if (present(entry.asOf)) addText(card, 'p', '当时行情　' + dateText(entry.asOf) + (Number.isFinite(entry.last) ? ' · ' + entry.last + ' 元' : ''));
      if (entry.strategy) showTradeStrategy(card, entry.strategy, entry.asOf, true);
      else if (entry.rotation) showRotation(card, entry.rotation, true);
      else addText(card, 'p', entry.summary);
      if (pointForOrder(entry.tradePoint,entry)) {
        const p = entry.tradePoint;
        addText(card,'h3',entry.side === '买入' ? '当时的买点判断 · 回顾' : '当时的卖点判断 · 回顾');
        addText(card,'p',[p.headline,p.price,p.trigger].filter(present).join(' · '));
      }
      const pool = entry.orderAlternatives;
      if (pool?.targetCode === entry.code && Array.isArray(pool.rows)) {
        const rows = pool.rows.filter(r => /^\d{6}$/.test(r?.code || '') && r.code !== entry.code && present(r.name)).slice(0,2);
        if (rows.length || (pool.status === 'none' && present(pool.reason))) {
          addText(card,'h3','首次分析时的备选 · 回顾');
          if (present(pool.asOf)) addText(card,'small','比较截至 ' + dateText(pool.asOf));
          if (!rows.length) addText(card,'p',pool.reason);
          for (const row of rows) {
            const status = alternativeAssessment(row,pool.status).eligible ? '当时可复核入场' : '当时仅观察';
            addText(card,'p',row.name + ' ' + row.code + ' · ' + status);
            if (present(row.nextCheck)) addText(card,'small','当时复核条件　' + row.nextCheck);
          }
        }
      }
      [['大盘推演',entry.marketOutlook],['买卖参考点',entry.priceLevels],['次日预案',entry.nextDayPlan]].forEach(function (pair) {
        if (present(pair[1])) addText(card, 'p', pair[0] + '　' + pair[1]);
      });
      if (!entry.strategy && present(entry.sizing) && entry.sizing !== entry.summary) addText(card, 'p', entry.sizing);
      if (!entry.strategy && Array.isArray(entry.actions)) {
        const list = document.createElement('ul');
        entry.actions.forEach(action => addText(list, 'li', action));
        card.appendChild(list);
      }
      const evidence = document.createElement('details');
      evidence.className = 'sizing-details';
      addText(evidence, 'summary', '当时的判断依据');
      if (present(entry.screenerSummary)) addText(evidence, 'p', entry.screenerSummary);
      if (present(entry.orderComparison?.summary)) addText(evidence, 'p', entry.orderComparison.summary);
      if (entry.orderVsQuote && present(entry.orderVsQuote.description))
        addText(evidence, 'p', '委托时盘口　' + entry.orderVsQuote.description);
      if (entry.orderPayoff) renderPayoff(evidence, entry.orderPayoff);
      if (entry.activityScreen) renderActivityScreen(evidence, entry.activityScreen);
      if (present(entry.relativeStrengthSummary)) addText(evidence, 'p', entry.relativeStrengthSummary);
      if (present(entry.sectorBuyingSummary)) addText(evidence, 'p', entry.sectorBuyingSummary);
      if (entry.monthlyLinkage) renderMonthlyLinkage(evidence, entry.monthlyLinkage);
      if (present(entry.reboundSummary)) addText(evidence, 'p', entry.reboundSummary);
      if (entry.marketRadar) {
        const scan = document.createElement('div');
        evidence.appendChild(scan);
        renderRadar(scan, entry.marketRadar, 'journal');
      }
      if (entry.strategy && present(entry.summary)) addText(evidence, 'p', entry.summary);
      [['行情',entry.market],['板块',entry.sector],['外围与事件',entry.backdrop],['成交历史',entry.history]].forEach(function (pair) {
        if (present(pair[1]) && pair[1] !== '-') addText(evidence, 'p', pair[0] + '　' + pair[1]);
      });
      (entry.limitations || []).forEach(item => addText(evidence, 'p', item));
      if (evidence.children.length > 1) card.appendChild(evidence);
      const label = addText(card, 'label', '实际执行');
      label.className = 'journal-exec-bar';
      const select = document.createElement('select');
      ['待核对', '未成交', '部分成交', '已成交'].forEach(value => addText(select, 'option', value));
      select.value = entry.execution;
      label.appendChild(select);
      const receipt = document.createElement('div');
      card.appendChild(receipt);
      const countLabel = addText(receipt, 'label', '成交回报中的合计股数');
      const count = document.createElement('input');
      count.type = 'number'; count.min = '1'; count.step = '1'; count.inputMode = 'numeric';
      count.placeholder = '未核实可留空';
      countLabel.appendChild(count);
      const timingLabel = addText(receipt, 'label', '成交时原建议是否仍有效');
      const timing = document.createElement('select');
      [['unknown','待核实'],['confirmed','已核实，当时有效'],['miss','已核实，当时不符合']].forEach(([value, label]) => {
        addText(timing, 'option', label).value = value;
      });
      timingLabel.appendChild(timing);
      const submit = addText(receipt, 'button', '保存成交核对');
      submit.type = 'button';
      const verdict = addText(card, 'small', '');
      function showReceipt() {
        const trade = entry.execution === '已成交' || entry.execution === '部分成交';
        receipt.hidden = !trade || typeof window.AndroidHost.markDecisionFill !== 'function';
        count.value = Number.isInteger(entry.fillShares) ? entry.fillShares : '';
        timing.value = entry.fillTiming || 'unknown';
        verdict.textContent = executionLabel(entry);
      }
      function refreshAfterMark() {
        stamp.textContent = dateText(entry.at) + ' · ' + entry.execution;
        showReceipt();
        status.textContent = '已保存执行标记。';
        if (journalPending) refreshMarkedSummary = true;
        else requestJournalPage('summary');
      }
      select.addEventListener('change', function () {
        let saved = false;
        try { saved = window.AndroidHost.markDecision(entry.id, select.value); } catch (error) {}
        if (saved) {
          entry.execution = select.value;
          delete entry.fillShares;
          delete entry.fillTiming;
          refreshAfterMark();
        } else { select.value = entry.execution; status.textContent = '未能保存执行标记，请重试。'; }
      });
      submit.addEventListener('click', function () {
        const raw = count.value.trim();
        if (count.validity.badInput || (raw && (!/^[1-9]\d*$/.test(raw) || Number(raw) > 2147483647))) {
          status.textContent = '请输入实际成交的正整数股数。'; return;
        }
        let saved = false;
        try { saved = window.AndroidHost.markDecisionFill(entry.id, entry.execution, Number(raw), timing.value); } catch (_) {}
        if (!saved) { status.textContent = '成交核对未能保存，请重试。'; return; }
        entry.fillShares = raw ? Number(raw) : null;
        entry.fillTiming = timing.value;
        refreshAfterMark();
      });
      showReceipt();
    }
    card.addEventListener('toggle', fillDetails);
    return card;
  }

  function journalPageResult(requestId, payload, error) {
    if (journalPending?.id !== requestId || page !== 'journal') return;
    const {kind, range} = journalPending;
    journalPending = null;
    const status = id('journalMessage');
    const more = id('journalMore');
    more.disabled = false;
    try {
      if (error || !Array.isArray(payload?.page?.items)) throw new Error();
      const data = payload.page;
      if (kind === 'first') decisionPages = [data.items];
      if (kind === 'more') decisionPages.push(data.items);
      if (kind !== 'summary') decisionMore = !!data.more;
      if (kind !== 'more') {
        lastJournalOverview = payload.overview;
        lastJournalActivity = payload.overview?.activity || null;
        id('journalProfit').textContent = realizedText(lastJournalOverview);
        if (kind === 'first') {
          window.AccountReview.render(range, payload.account);
          if (accountChangedDuringLoad) { accountChangedDuringLoad = false; window.AccountReview.refresh(); }
        }
        lastJournalFirstItems = Array.isArray(data.items) ? data.items : [];
        lastJournalSummary = data.summary || null;
        const heading = id('journalListHeading');
        if (heading) {
          const n = lastJournalSummary ? lastJournalSummary.total : lastJournalFirstItems.length;
          heading.textContent = (range.mode === 'all' ? '全部' : range.shortTitle) + '委托记录' + (n > 0 ? '（' + n + ' 笔）' : '');
        }
        renderJournalStats(range);
        renderJournalCoach(range, payload.coach);
        id('journalCoachCard').hidden = false;
        if (kind === 'summary') { status.textContent = '已保存执行标记。'; return; }
      }
      const fragment = document.createDocumentFragment();
      data.items.forEach(function (entry) {
        fragment.appendChild(journalCard(entry, status));
        journalBefore = entry.id;
      });
      id('journalRows').appendChild(fragment);
      status.textContent = journalBefore ? '' : (range.mode === 'all' ? '本版本生成的第一份建议会出现在这里。' : range.shortTitle + '暂无保存的委托建议。');
      more.textContent = '更早的建议';
      more.hidden = !data.more;
    } catch (_) {
      if (kind === 'more') decisionPageError = true;
      if (kind === 'first') id('journalProfit').textContent = '本机复盘暂未读取。';
      status.textContent = kind === 'summary' ? '执行标记已保存，重新进入可刷新统计。' : '未能读取本机复盘，请重试。';
      if (kind !== 'summary') { more.textContent = '重新读取'; more.hidden = false; }
    } finally {
      renderJournalDetail();
      if (refreshMarkedSummary) { refreshMarkedSummary = false; requestJournalPage('summary'); }
    }
  }

  function missingSetup() {
    if (setup.mode === 'computer') return setup.paired ? '' : '与电脑配对';
    const missing = [];
    if (!setup.hasKey) missing.push('填写 API Key');
    if (!setup.hasHistory) missing.push('同步或导入历史成交记录');
    return missing.join('、');
  }

  function readSetup() {
    try {
      const state = JSON.parse(window.AndroidHost.mobileSettings());
      if (!state || (state.mode !== 'phone' && state.mode !== 'computer')) throw new Error();
      setup = {mode: state.mode, hasKey: state.hasKey === true, hasHistory: state.hasHistory === true,
        reviewModel: state.reviewModel,
        paired: state.paired === true, historyStatus: typeof state.historyStatus === 'string' ? state.historyStatus : ''};
    } catch (error) {
      // Older paired installations keep the computer route if the direct-mode bridge is absent.
      let paired = false;
      try { paired = window.AndroidHost.isPaired() === true; } catch (ignored) {}
      setup = {mode: paired ? 'computer' : 'phone', hasKey:false, hasHistory:false, paired:paired, historyStatus:''};
    }
    const phone = setup.mode === 'phone';
    id('modePhone').checked = phone;
    id('modeComputer').checked = !phone;
    const advanced = setup.reviewModel === 'gpt-6.2-astra';
    id('modelStandard').checked = !advanced;
    id('modelAdvanced').checked = advanced;
    id('phonePanel').hidden = !phone;
    if (phone && page === 'rules') window.TzzbPanel.render();
    id('computerPanel').hidden = phone;
    id('keyState').textContent = setup.hasKey ? '密钥已保存到手机。' : '尚未填写。请在弹出的原生输入框中粘贴密钥。';
    id('setKey').textContent = setup.hasKey ? '更换 API Key' : '填写 API Key';
    id('removeKey').hidden = !setup.hasKey;
    id('historyState').textContent = setup.historyStatus || (setup.hasHistory ? '已导入历史成交记录。' : '尚未导入记录文件。');
    id('pairingState').textContent = setup.paired ? '已保存电脑配对。更换电脑时可更新配对码。' : '手机还没有与分析服务配对。';
    id('dataNote').textContent = (phone ? '手机将证券代码发给腾讯查询行情，并将' : '电脑将') +
      '核对后的委托、历史成交摘要、行情及匹配到的股票笔记发给 OpenAI。点“直接用截图分析”会发送所选原图。';
    id('connect').textContent = phone ? '手机分析设置' : '电脑连接设置';
    const missing = missingSetup();
    id('setupNeeded').textContent = (phone ? '手机分析' : '电脑分析') + '还需' + missing + ' ›';
    refreshScreenshotAction();
  }

  function chooseMode(event) {
    const mode = event.target.value;
    let saved = false;
    try { saved = window.AndroidHost.setReviewMode(mode) === true; } catch (error) {}
    readSetup();
    resetError('deviceError');
    if (!saved) return invalid('modeError', '未能切换分析方式，请重试。');
    resetError('modeError');
  }

  function chooseReviewModel(event) {
    let saved = false;
    try { saved = window.AndroidHost.setReviewModel(event.target.value) === true; } catch (error) {}
    readSetup();
    if (!saved) return invalid('modelError', '未能保存手机分析模型，请重试。');
    resetError('modelError');
  }

  function settingsChanged() {
    journalAiInflight = null;
    journalAiCache.clear();
    readSetup();
    if (page === 'journal') refreshJournalData();
    // Configuration may replace the key or an imported file without changing its display name.
    if (page === 'result' && !id('orderSummary').hidden) {
      clearAnalysis();
      showState('配置已更新', '请重新核对本笔委托后再请求分析。', 'error');
    }
  }

  function deviceAction(action) {
    resetError('deviceError');
    try { window.AndroidHost[action](); }
    catch (error) { invalid('deviceError', '未能打开手机设置，请返回后重试。'); }
  }

  function savePairing(event) {
    event.preventDefault();
    const code = id('pairingCode').value.trim();
    if (!code) return invalid('pairError', '请粘贴电脑上的完整配对码。', id('pairingCode'));
    let ok = false;
    try { ok = window.AndroidHost.savePairing(code) === true; }
    catch (error) { /* The local bridge reports failure without exposing the secret. */ }
    if (!ok) return invalid('pairError', '配对未保存，请检查是否复制了完整的配对码。', id('pairingCode'));
    id('pairingCode').value = '';
    resetError('pairError');
    goTo('order', true);
  }

  function saveRules(event) {
    event.preventDefault();
    const amount = clean(id('amountLimit').value);
    const position = clean(id('positionLimit').value);
    if (amount && !(decimal(amount, 3, maxMoney) > 0)) {
      return invalid('rulesError', '金额上限须大于 0 且小于 1,000 亿元，最多 3 位小数。', id('amountLimit'));
    }
    if (position && !(decimal(position, 2, 10000) > 0)) {
      return invalid('rulesError', '仓位上限须大于 0 且不超过 100%，最多 2 位小数。', id('positionLimit'));
    }
    const updated = {
      amount: amount ? String(Number(amount)) : '',
      position: position ? String(Number(position)) : ''
    };
    const budget = clean(id('lossBudget').value);
    if (budget && decimal(budget, 2, Math.floor(maxMoney / 10)) === null) {
      return invalid('rulesError', '请填写零或正数，最多两位小数且小于 1,000 亿元。', id('lossBudget'));
    }
    updated.lossBudget = budget ? String(Number(budget)) : '';
    updated.lossCostReserve = rules.lossCostReserve;
    try {
      localStorage.setItem(ruleKey, JSON.stringify(updated));
      rules = updated;
      storageIssue = false;
    } catch (error) {
      return invalid('rulesError', '规则未能保存，请重试。');
    }
    resetError('orderError');
    goTo('order', true);
  }

  function readOrder() {
    const side = selectedValue('side');
    if (side !== '买入' && side !== '卖出') {
      return invalid('orderError', '请选择本次委托的买卖方向。', document.querySelector('input[name="side"]'));
    }
    const code = clean(id('code').value);
    if (!/^\d{6}$/.test(code)) return invalid('orderError', '请输入 6 位证券代码。', id('code'));
    const market = id('market').checked;
    const price = market ? null : decimal(id('price').value, 3, 999999999);
    if (!market && !(price > 0)) return invalid('orderError', '请填写委托价格（大于 0、小于 100 万元，最多 3 位小数）。如为市价单，请勾选“市价委托”。', id('price'));
    const quantity = decimal(id('quantity').value, 0, 99999999);
    if (!(quantity > 0)) return invalid('orderError', '委托数量须为 1 至 99,999,999 的整数。', id('quantity'));
    const amount = market ? null : price * quantity;
    if (amount !== null && (!Number.isSafeInteger(amount) || amount > maxMoney)) {
      return invalid('orderError', '本次金额超过支持范围，请核对价格和数量。', id('quantity'));
    }
    let assets = null;
    let holding = null;
    if (side === '买入' && rules.position && !market) {
      const assetsText = clean(id('assets').value);
      const holdingText = clean(id('holding').value);
      assets = decimal(assetsText, 3, maxMoney);
      holding = decimal(holdingText, 3, maxMoney);
      if (assetsText && !(assets > 0)) return invalid('orderError', '总资产须大于 0 且小于 1,000 亿元，最多 3 位小数。', id('assets'));
      if (holdingText && holding === null) return invalid('orderError', '持仓市值须在 0 至 1,000 亿元之间（不含上限），最多 3 位小数。', id('holding'));
      if (assets !== null && holding !== null && holding > assets) {
        return invalid('orderError', '持仓市值超过总资产，请核对两项金额。', id('holding'));
      }
    }
    return {side: side, code: code, price: price, quantity: quantity, amount: amount, assets: assets, holding: holding};
  }

  function amountResult(order) {
    if (!rules.amount) return {status: '未设置', detail: '可在“我的规则”中设置单笔委托金额上限。'};
    const cap = decimal(rules.amount, 3, maxMoney);
    if (order.amount === null) return {kind: 'pending', status: '金额待定', detail: '市价委托的成交金额尚未确定，暂无法与 ' + money(cap) + ' 元的上限比较。'};
    const exceeded = order.amount > cap;
    return {
      kind: exceeded ? 'exceeded' : 'within', status: exceeded ? '超出上限' : '在上限内',
      detail: '你的上限为 ' + money(cap) + ' 元。' +
        (exceeded ? '本笔预计超出 ' + money(order.amount - cap) + ' 元。' : '')
    };
  }

  function positionResult(order) {
    if (!rules.position) return {status: '未设置', detail: '可在“我的规则”中设置买入后单股仓位上限。'};
    if (order.side === '卖出') return {status: '本笔不适用', detail: '此规则仅在买入时检查。'};
    if (order.amount === null) return {kind: 'pending', status: '待核对', detail: '市价买入的成交价尚未确定，暂无法核对 ' + rules.position + '% 的仓位上限。'};
    if (order.assets === null || order.holding === null) {
      return {kind: 'pending', status: '待核对', detail: '请返回补全账户总资产和该股当前持仓市值。'};
    }
    // Divide first so even large asset values compare exactly at the threshold.
    const capBps = decimal(rules.position, 2, 10000);
    const cap = Math.floor(order.assets / 10000) * capBps + Math.floor((order.assets % 10000) * capBps / 10000);
    const after = order.holding + order.amount;
    const exceeded = after > cap;
    return {
      kind: exceeded ? 'exceeded' : 'within', status: exceeded ? '超出上限' : '在上限内',
      detail: '按委托价估算，买入后该股占总资产约 ' + (after / order.assets * 100).toFixed(2) +
        '%，你的上限为 ' + rules.position + '%。' + (exceeded ? '预计市值超出上限对应金额 ' + money(after - cap) + ' 元。' : '')
    };
  }

  function renderRule(title, result) {
    const row = document.createElement('div');
    row.className = 'rule-row';
    const label = document.createElement('div');
    label.className = 'rule-label';
    const heading = document.createElement('h3');
    heading.textContent = title;
    const badge = document.createElement('span');
    badge.className = 'badge ' + (result.kind || '');
    badge.textContent = result.status;
    const detail = document.createElement('p');
    detail.className = 'hint';
    detail.textContent = result.detail;
    label.appendChild(heading);
    label.appendChild(badge);
    row.appendChild(label);
    row.appendChild(detail);
    id('ruleResults').appendChild(row);
  }

  function disciplineResults(side) {
    if (side === '卖出') {
      const reason = selectedValue('sellReason');
      if (reason === 'trigger') return [{
        title: '卖出原因', status: '触发退出条件', detail: '核对准备卖出的数量是否符合原定退出计划。'
      }];
      if (reason === 'risk') return [{
        title: '卖出原因', status: '主动降低风险', detail: '核对卖出数量与计划降低的持仓规模是否一致。'
      }];
      return [{
        title: '卖出原因', status: reason ? '其他或未确定' : '未填写',
        detail: '复盘时可以记下卖出时发生了什么，方便以后区分风险变化与盘中情绪。'
      }];
    }
    const entry = selectedValue('entry');
    const exit = selectedValue('exit');
    return [
      {title: '买入条件', status: entry === 'met' ? '已确认' : entry === 'unmet' ? '尚未满足' : '待明确',
       kind: entry === 'met' ? 'within' : 'pending',
       detail: entry === 'met' ? '你已确认本笔符合计划中的入场条件。'
          : entry === 'unmet' ? '计划中的条件尚未出现。先列出还缺的信号，再决定是否提交。'
          : '用一句话说清买入需要出现什么信号，并与眼前的情况核对。'},
      {title: '退出条件', status: exit === 'defined' ? '已明确' : '待明确',
       kind: exit === 'defined' ? 'within' : 'pending',
       detail: exit === 'defined' ? '你已确认本笔的退出条件。'
          : '写下什么变化会使这次买入的理由失效，以及届时准备采取的动作。'}
    ];
  }

  function checkOrder(event) {
    if (event) event.preventDefault();
    if (pendingRequest) return;
    resetError('orderError');
    const order = readOrder();
    if (!order) return;
    if (awaitingImage || screenshotReviewState !== 'idle') {
      awaitingImage = false;
      cancelScreenshotReview();
      setScreenshotStatus('');
      id('shareStatus').textContent = '已使用你核对的委托信息。';
    }
    id('orderSummary').hidden = false;
    id('localDetails').hidden = false;
    id('screenshotOrder').hidden = true;
    id('resultTitle').textContent = '交易前分析';
    const market = order.amount === null;
    id('summaryOrder').textContent = order.side + ' ' + order.code + ' · ' +
      (market ? '市价 · ' : money(order.price) + ' 元 × ') + order.quantity + ' 股';
    id('summaryAmount').textContent = market ? '委托金额待成交' : '¥ ' + money(order.amount);
    id('amountCaption').hidden = market;
    const amount = amountResult(order);
    const position = positionResult(order);
    const discipline = disciplineResults(order.side);
    let heading = order.side === '卖出' ? '卖出前核对' : '买入条件与退出条件已确认';
    if (amount.kind === 'exceeded' || position.kind === 'exceeded') heading = '委托超出你设置的上限';
    else if (discipline.some(function (item) { return item.kind === 'pending'; })) heading = '买入计划还有待核对项';
    else if (market && (amount.kind === 'pending' || position.kind === 'pending')) heading = '市价委托的附加上限待核对';
    else if (position.kind === 'pending') heading = '仓位规则待核对';
    id('resultHeading').textContent = heading;
    id('ruleResults').textContent = '';
    discipline.forEach(function (item) { renderRule(item.title, item); });
    if (rules.amount) renderRule('单笔委托金额', amount);
    if (rules.position) renderRule('买入后单股仓位', position);
    const omitted = [];
    if (!rules.amount) omitted.push('单笔金额');
    if (!rules.position) omitted.push('买入后单股仓位');
    id('limitNote').textContent = omitted.length ? '未设置附加上限：' + omitted.join('、') + '。' : '';
    id('limitNote').hidden = !omitted.length;
    id('localDetails').open = false;
    goTo('result', true);
    requestAnalysis(order);
  }

  function clearAnalysis() {
    submittedOrder = null;
    comparisonRefresh = null;
    clearTimeout(sectorExpiry?.timer);
    sectorExpiry = null;
    clearTimeout(decisionTimer);
    clearTimeout(reportExpiryTimer);
    currentDecision = null;
    const previous = pendingRequest;
    pendingRequest = '';
    window.clearTimeout(requestTimeout);
    requestTimeout = null;
    if (previous) {
      try {
        if (window.AndroidHost.cancelAnalysis) window.AndroidHost.cancelAnalysis(previous);
      } catch (error) { /* Late callbacks are discarded by their request ID. */ }
    }
    id('analysisSummary').textContent = '';
    id('analysisSections').textContent = '';
    id('analysisMeta').textContent = '';
    id('gptReport').hidden = true;
    id('analysisState').hidden = true;
    id('analysisStatus').textContent = '';
    id('analysisHeading').textContent = '';
    id('retry').hidden = true;
    id('connect').hidden = true;
  }

  function showState(heading, message, phase) {
    id('analysisState').hidden = false;
    id('analysisState').className = 'card analysis-state ' + (phase === 'wait' ? 'working' : 'problem');
    id('analysisHeading').textContent = heading;
    id('analysisStatus').textContent = message;
    id('connect').hidden = phase === 'wait';
    id('retry').hidden = phase !== 'error';
  }

  function analysisPayload(order) {
    const buy = order.side === '买入';
    const entry = {met: '已满足', unmet: '未满足', unknown: '还不确定'};
    const exit = {defined: '已明确', unknown: '还没定'};
    const sellReason = {trigger: '触发退出条件', risk: '主动降低风险', other: '其他或未确定'};
    return {
      order: {
        code: order.code, side: order.side, type: order.price === null ? '市价' : '限价',
        price: order.price === null ? null : money(order.price).replace(/,/g, ''),
        quantity: order.quantity, assets: order.assets === null ? null : order.assets / 1000,
        holding: order.holding === null ? null : order.holding / 1000
      },
      plan: {
        entry: buy ? entry[selectedValue('entry')] || '' : '',
        exit: buy ? exit[selectedValue('exit')] || '' : '',
        sellReason: buy ? '' : sellReason[selectedValue('sellReason')] || ''
      },
      limits: setup.mode === 'phone' ? {amount:rules.amount, position:rules.position, lossBudget:rules.lossBudget}
        : {amount: rules.amount, position: rules.position}
    };
  }

  function requestAnalysis(order) {
    clearAnalysis();
    readSetup();
    const missing = missingSetup();
    if (missing) {
      showState('本笔尚未发送', '请先' + missing + '。设置后返回核对委托，再点按分析。', 'setup');
      return;
    }
    const request = String(Date.now()) + String(++nextRequest);
    pendingRequest = request;
    const phone = setup.mode === 'phone';
    showState('正在请求 GPT 分析', phone ? '手机正在准备历史成交与行情，并向 OpenAI 请求本笔分析。' :
      '等待电脑读取成交记录和行情，并取得本笔委托的分析。', 'wait');
    requestTimeout = window.setTimeout(function () {
      if (pendingRequest !== request) return;
      clearAnalysis();
      showState('未收到本笔分析', phone ? '等待超时。请检查手机网络。如果平时使用代理访问 OpenAI，请确认代理已开启并对本应用生效，再重试。' :
        '等待超时。请确认手机能连到电脑分析服务。若电脑通过代理访问 OpenAI，请检查电脑代理后重试。', 'error');
    }, 180000);
    const payload = analysisPayload(order);
    submittedOrder = payload.order;
    try { window.AndroidHost.analyze(JSON.stringify(payload), request); }
    catch (error) { analysisFailed(request, '未能启动分析请求，请检查分析设置后重试。'); }
  }

  function completed(request) {
    if (!pendingRequest || String(request) !== pendingRequest || page !== 'result') return false;
    window.clearTimeout(requestTimeout);
    requestTimeout = null;
    pendingRequest = '';
    return true;
  }

  function analysisFailed(request, reason) {
    if (!completed(request)) return;
    const message = typeof reason === 'string' && reason.trim() ? reason.trim().slice(0, 500) : '未取得有效回复，请检查网络和分析设置后重试。';
    showState('本次未取得 GPT 分析', message, 'error');
  }

  function addText(parent, tag, text) {
    const element = document.createElement(tag);
    element.textContent = text;
    parent.appendChild(element);
    return element;
  }

  function reportSection(title, content, sections = id('reportEvidence')) {
    if (Array.isArray(content)) {
      if (content.length === 0) return;
      addText(sections, 'h3', title);
      const list = document.createElement('ul');
      content.forEach(function (item) { addText(list, 'li', item); });
      sections.appendChild(list);
    } else {
      addText(sections, 'h3', title);
      addText(sections, 'p', content);
    }
  }

  function present(value) {
    return typeof value === 'string' && Boolean(value.trim());
  }

  function textList(value) {
    return Array.isArray(value) && value.every(present);
  }

  function dateText(value) {
    if (!present(value)) return '时间未提供';
    if (/^\d{4}-\d{2}-\d{2}T/.test(value)) {
      const date = new Date(value);
      if (!Number.isNaN(date.getTime())) {
        // UTC+8 has no daylight saving time. Use one timezone for both market and model data.
        return new Date(date.getTime() + 8 * 3600000).toISOString().slice(0, 19).replace('T', ' ') + '（北京时间）';
      }
    }
    return value;
  }

  function validReport(data) {
    const advice = data && data.advice;
    const meta = data && data.meta;
    return advice && meta && present(advice.summary) && present(advice.history) &&
      present(advice.market) && textList(advice.actions) && textList(advice.limitations) &&
      present(meta.model) && present(meta.generatedAt) && Number.isSafeInteger(meta.historyCount) && meta.historyCount >= 0;
  }

  function analysisDone(request, data) {
    if (!pendingRequest || String(request) !== pendingRequest || page !== 'result') return;
    if (!validReport(data)) {
      analysisFailed(request, '返回的分析内容不完整，请重新请求。');
      return;
    }
    completed(request);
    renderReport(data);
  }

  function renderPeerHistory(history, targetCode, sections = id('analysisSections')) {
    if (!history) return;
    const rows = Array.isArray(history.rows) ? history.rows.filter(function (row) {
      return row && /^\d{6}$/.test(row.code) && Number.isFinite(row.returnPct) &&
        Number.isFinite(row.annualizedVolatilityPct) && row.annualizedVolatilityPct >= 0 && Number.isFinite(row.maxDrawdownPct);
    }) : [];
    const code = targetCode || history.targetCode;
    const target = rows.find(function (row) { return row.code === code; });
    const peers = rows.filter(function (row) { return row.code !== code; });
    if (history.available !== true || !target || !peers.length) {
      addText(sections, 'p', '本次缺少目标股与同业在同一区间的完整历史数据。').className = 'peer-note';
      return;
    }
    const table = document.createElement('table');
    table.className = 'peer-history';
    const period = ['同业历史表现'];
    if (present(history.from) && present(history.to)) period.push(history.from + ' 至 ' + history.to);
    if (Number.isInteger(history.sessions) && history.sessions > 0) period.push(history.sessions + ' 个交易日');
    table.createCaption().textContent = period.join(' · ');
    const heading = table.createTHead().insertRow();
    ['股票', '区间涨跌幅', '年化波动率', '最大回撤幅度'].forEach(function (label) {
      addText(heading, 'th', label).scope = 'col';
    });
    const steadier = new Set(Array.isArray(history.steadierCodes) ? history.steadierCodes : []);
    const body = table.createTBody();
    [target].concat(peers).forEach(function (item) {
      const row = body.insertRow();
      const stock = addText(row, 'th', present(item.name) ? item.name : item.code);
      stock.scope = 'row';
      if (present(item.name)) addText(stock, 'small', item.code);
      if (item === target) addText(stock, 'small', '目标股');
      else if (steadier.has(item.code)) addText(stock, 'small', '区间内较稳');
      addText(row, 'td', (item.returnPct > 0 ? '+' : '') + item.returnPct.toFixed(2) + '%');
      addText(row, 'td', item.annualizedVolatilityPct.toFixed(2) + '%');
      addText(row, 'td', Math.abs(item.maxDrawdownPct).toFixed(2) + '%');
    });
    sections.appendChild(table);
  }

  function showRotation(parent, rotation, historical) {
    if (!rotation || !Array.isArray(rotation.alternatives) || !present(rotation.summary) || !present(rotation.holdingPlan)) return;
    const box = document.createElement('section');
    box.className = 'rotation-plan';
    parent.appendChild(box);
    addText(box, 'h3', historical ? '当时的换仓评估' : '换仓评估');
    const expire = () => {
      box.replaceChildren();
      addText(box, 'p', '换仓依据已过期，重新分析后再核对替代标的。');
    };
    const delay = rotation.validUntilMs - Date.now();
    if (!historical && !(Number.isSafeInteger(rotation.validUntilMs) && delay > 0 && delay <= 180000)) {
      expire();
      return;
    }
    addText(box, 'p', rotation.summary);
    addText(box, 'p', rotation.holdingPlan);
    if (!historical) setTimeout(expire, delay + 1);
  }

  function showTradeStrategy(parent, strategy, asOf, historical = false) {
    if (strategy.rotation) showRotation(parent, strategy.rotation, historical);
    const tone = Number.isInteger(strategy.shares) && strategy.shares > 0 ? 'go'
      : Number.isInteger(strategy.upperBoundShares) && strategy.upperBoundShares > 0 ? 'warn' : 'hold';
    const facts = document.createElement('dl');
    facts.className = 'trade-strategy strategy-' + tone;
    const strip = document.createElement('div');
    strip.className = 'strategy-strip';
    const qtyLabel = Number.isInteger(strategy.shares) ? strategy.shares + ' 股'
      : Number.isInteger(strategy.upperBoundShares) ? '上限 ' + strategy.upperBoundShares + ' 股' : '待核对';
    const badge = addText(strip, 'span', (strategy.rotation ? '原单新增 ' : '建议执行：') + qtyLabel);
    badge.className = 'strategy-pill pill-' + tone;
    if (present(strategy.phase)) {
      addText(strip, 'span', strategy.phase).className = 'strategy-phase';
    }
    facts.appendChild(strip);
    [['股数',strategy.quantity],['时机',strategy.timing],['失效条件',strategy.invalidation]].forEach(function (pair) {
      if (present(pair[1])) { addText(facts, 'dt', pair[0]); addText(facts, 'dd', pair[1]); }
    });
    parent.appendChild(facts);
    if (present(asOf)) addText(parent, 'small', '判断所用行情　' + dateText(asOf) + (strategy.phase ? ' · ' + strategy.phase : ''));
  }

  function renderOutlookCard(parent, title, content, kind) {
    if (!present(content)) return;
    const card = document.createElement('div');
    card.className = 'outlook-card outlook-' + kind;
    addText(card, 'h3', title);
    const sentences = content.split(/(?<=[。；！？])\s*/).map(s => s.trim()).filter(Boolean);
    if (sentences.length > 1) {
      const list = document.createElement('ul');
      list.className = 'outlook-list';
      sentences.forEach(function (line) { addText(list, 'li', line); });
      card.appendChild(list);
    } else {
      addText(card, 'p', content);
    }
    parent.appendChild(card);
  }

  function renderPriceRuler(parent, trends, minutes, marketPrice, orderPayoff) {
    const stock = trends && trends.stock;
    const hasPayoff = validPayoff(orderPayoff);
    if ((!stock || !stock.available) && !hasPayoff) return;
    const bar = minutes && minutes.stock;
    const price = Number.isFinite(marketPrice) ? marketPrice
      : (stock && stock.intraday && Number.isFinite(stock.intraday.price) ? stock.intraday.price
      : (stock && Number.isFinite(stock.close) ? stock.close : (hasPayoff ? orderPayoff.entry : NaN)));
    const box = document.createElement('div');
    box.className = 'price-ruler';
    addText(box, 'div', '关键买卖与技术锚点').className = 'ruler-title';
    const chips = document.createElement('div');
    chips.className = 'anchor-chips';
    function chip(label, val, cls) {
      if (!Number.isFinite(val)) return;
      const item = document.createElement('span');
      item.className = 'anchor-chip ' + (cls || '');
      addText(item, 'small', label);
      addText(item, 'b', Number(val.toFixed(3)) + '');
      chips.appendChild(item);
    }
    chip('当前/参考价', price, 'chip-spot');
    if (hasPayoff) {
      chip('失效止损 S', orderPayoff.stop, 'chip-stop');
      chip((orderPayoff.targetSource || '目标位') + ' T', orderPayoff.target, 'chip-target');
    }
    if (bar && Number.isFinite(bar.vwap)) chip('分时均价', bar.vwap, 'chip-vwap');
    if (stock && stock.available) {
      chip('5日线 MA5', stock.ma5, 'chip-ma');
      chip('10日线 MA10', stock.ma10, 'chip-ma');
      chip('20日线 MA20', stock.ma20, 'chip-ma');
      if (Number.isFinite(stock.atr5)) {
        const item = document.createElement('span');
        item.className = 'anchor-chip';
        addText(item, 'small', '5日均波幅 ATR');
        addText(item, 'b', Number(stock.atr5.toFixed(3)) + (Number.isFinite(stock.atr5Pct) ? ' (' + stock.atr5Pct + '%)' : ''));
        chips.appendChild(item);
      }
    }
    box.appendChild(chips);
    const low = stock && Number.isFinite(stock.recent5Low) ? stock.recent5Low : (hasPayoff ? orderPayoff.stop : NaN);
    const high = stock && Number.isFinite(stock.recent5High) ? stock.recent5High : (hasPayoff ? orderPayoff.target : NaN);
    const lowLabel = stock && Number.isFinite(stock.recent5Low) ? '5日低 ' : '止损位 ';
    const highLabel = stock && Number.isFinite(stock.recent5High) ? '5日高 ' : '目标位 ';
    if (Number.isFinite(low) && Number.isFinite(high) && high > low && Number.isFinite(price)) {
      const pos = Math.max(0, Math.min(100, Math.round((price - low) / (high - low) * 100)));
      const trackWrap = document.createElement('div');
      trackWrap.className = 'ruler-track-wrap';
      const labels = document.createElement('div');
      labels.className = 'ruler-labels';
      addText(labels, 'span', lowLabel + low);
      addText(labels, 'span', '区间位置 ' + pos + '%');
      addText(labels, 'span', highLabel + high);
      const track = document.createElement('div');
      track.className = 'ruler-track';
      const fill = document.createElement('div');
      fill.className = 'ruler-fill';
      fill.style.width = pos + '%';
      track.appendChild(fill);
      if (stock && Number.isFinite(stock.ma5) && stock.ma5 >= low && stock.ma5 <= high) {
        const maPos = Math.max(0, Math.min(100, Math.round((stock.ma5 - low) / (high - low) * 100)));
        const maTick = document.createElement('div');
        maTick.className = 'ruler-ma-tick';
        maTick.style.left = maPos + '%';
        maTick.title = 'MA5 ' + stock.ma5;
        track.appendChild(maTick);
      }
      trackWrap.appendChild(labels);
      trackWrap.appendChild(track);
      box.appendChild(trackWrap);
    }
    parent.appendChild(box);
  }

  function reportDeadline(meta, advice, rotation, side) {
    const relevantRadar = side !== '卖出' && meta.marketRadar;
    if (advice.strategy?.expired || relevantRadar?.expired) return 0;
    let until = Infinity;
    if (rotation) {
      const deadline = rotation.validUntilMs;
      if (!Number.isSafeInteger(deadline) || deadline > Date.now() + 180000) return 0;
      until = deadline;
    }
    if (relevantRadar?.live || relevantRadar?.alertable) until = Math.min(until, radarExpiry(relevantRadar));
    if (['盘中快照','开盘集合竞价快照','收盘集合竞价快照'].includes(meta.marketFreshness)) {
      const stamp = Date.parse(meta.marketAsOf);
      if (!Number.isFinite(stamp) || stamp > Date.now() + 90000) return 0;
      const minutes = Math.floor((stamp + 8 * 3600000) / 60000) % 1440;
      const end = [[555,565],[570,690],[780,897],[897,900]].find(([a,b]) => minutes >= a && minutes < b);
      if (!end) return 0;
      until = Math.min(until, stamp + 180000, Math.floor(stamp / 60000) * 60000 + (end[1] - minutes) * 60000);
    }
    return until;
  }

  function shortReportText(text) {
    if (!present(text) || text.trim() === '-') return '';
    const line = text.trim().split(/(?<=[。！？])|\n/)[0].trim();
    return line.length <= 88 ? line : '';
  }

  function nextReview(text) {
    if (!present(text) || text.trim() === '-') return '';
    if (text.trim().length <= 80) return text.trim();
    return text.match(/[^。！？\n]+[。！？]?/g)?.map(s => s.trim())
      .find(s => s.length <= 80 && /复核|重新核对|再核对|等到|下一/.test(s)) || '';
  }

  function showChecks(parent, checks, expired, existingBox) {
    const names = {fail:'未通过',unknown:'待核实',pass:'通过'};
    const rows = checks.map(row => expired ? {...row,status:'unknown',detail:'本轮判断已过期，请在新报告中复核。'} : row);
    const priority = {fail:0,unknown:1,pass:2};
    rows.sort((a,b) => priority[a.status] - priority[b.status]);
    const counts = Object.keys(names).map(key => names[key] + ' ' + rows.filter(row => row.status === key).length);
    const opened = new Set(Array.from(existingBox?.querySelectorAll('details[open]') || [], item => item.dataset.label));
    const box = existingBox || document.createElement('section');
    box.replaceChildren();
    box.id = 'reportChecks';
    addText(box,'h3','检查项汇总');
    addText(box,'p',counts.join(' · ')).className = 'checks-count';
    const grid = document.createElement('div');
    grid.className = 'checks-grid';
    for (const row of rows) {
      const item = document.createElement('details');
      item.className = 'check-row';
      item.dataset.label = row.label;
      item.open = opened.has(row.label);
      item.dataset.status = row.status;
      const label = document.createElement('summary');
      const name = addText(label,'span',row.label);
      name.className = 'check-label';
      if (!expired && present(row.value)) addText(name,'small',row.value).className = 'check-value';
      addText(label,'span',names[row.status]).className = 'check-status';
      item.appendChild(label);
      addText(item,'p',row.detail);
      grid.appendChild(item);
    }
    box.appendChild(grid);
    if (!existingBox) parent.appendChild(box);
  }

  function expireOrderAlternatives() {
    const panel = id('orderAlternatives');
    if (!panel?.dataset.until || Date.now() < Number(panel.dataset.until)) return;
    delete panel.dataset.until;
    const content = panel.querySelector('.alternative-content');
    content.replaceChildren();
    addText(content, 'p', '备选依据已过期，请用最新行情复核。');
    const link = panel.querySelector('button');
    if (link) link.hidden = false;
  }

  function alternativeAssessment(row, status) {
    const source = Array.isArray(row.entryChecks) ? row.entryChecks : [];
    const checks = source.filter(check => present(check?.label) && ['pass','fail','unknown'].includes(check.status));
    const range = checks.find(check => check.label === '观察价区间' && check.status !== 'unknown' && present(check.detail));
    const failed = checks.find(check => check.status === 'fail' && check.priority === 'blocking') || checks.find(check => check.status === 'fail');
    const eligible = status === 'live' && row.entryEligible === true && !failed && range?.status === 'pass';
    return {checks,range,failed,eligible};
  }

  function showAlternativeRow(content, row, status) {
    const statusNames = {pass:'通过',fail:'未通过',unknown:'待核'};
    const {checks,range,failed,eligible} = alternativeAssessment(row,status);
    const item = document.createElement('div');
    item.className = 'alternative-stock';
    const use = eligible ? '可复核入场' : '仅观察';
    addText(item,'strong',row.name + ' ' + row.code + ' · ' + use);
    const relation = {sameSector:'同板块',otherSector:'其他板块'}[row.relation] || '与原股的板块关系待核';
    addText(item,'small',row.sector + ' · ' + relation).className = 'alternative-sector';
    const firstLine = shortReportText(row.advantage);
    if (firstLine) addText(item,'p',firstLine);
    if (range) addText(item,'p','观察价 · ' + (shortReportText(range.detail) || range.detail)).className = 'alternative-range';
    const blocker = failed || (!eligible && checks.find(check => check.status === 'unknown'));
    const fallback = {
      peers:'先核对该股当前的趋势、成交量和买价。',
      watchPeers:'等该股与板块的趋势、量能和买价确认。',
      close:'下个交易时段重新核对该股的量价。',
      live:'使用该股自己的限价和仓位复核新买单。'
    };
    const next = present(row.nextCheck) ? row.nextCheck : fallback[status];
    const focus = blocker ? blocker.label + statusNames[blocker.status] + '。' : '';
    addText(item,'p',focus + next).className = 'alternative-next';
    if (checks.length || firstLine !== row.advantage) {
      const details = document.createElement('details');
      details.className = 'alternative-checks';
      addText(details,'summary',checks.length ? '查看 ' + checks.length + ' 项核验依据' : '查看比较依据');
      if (firstLine !== row.advantage) addText(details,'p',row.advantage);
      for (const check of checks) {
        const line = addText(details,'p',check.label + ' · ' + statusNames[check.status]);
        if (present(check.detail)) addText(line,'span','　' + check.detail);
      }
      item.appendChild(details);
    }
    content.appendChild(item);
    return eligible;
  }

  function showOrderAlternatives(parent, data, order, expired, rotation, existingPanel) {
    const panel = existingPanel || document.createElement('section');
    panel.id = 'orderAlternatives';
    if (existingPanel) {
      panel.replaceChildren();
      delete panel.dataset.until;
    } else parent.appendChild(panel);
    addText(panel, 'h3', order.side === '卖出' ? '卖出后可观察的股票' : '备选股');
    const content = document.createElement('div');
    content.className = 'alternative-content';
    panel.appendChild(content);
    const pool = data.meta.orderAlternatives;
    const matched = /^\d{6}$/.test(order.code || '') && pool?.targetCode === order.code;
    const live = matched && pool.status === 'live';
    const watch = matched && pool.status === 'watchPeers';
    const close = matched && pool.status === 'close';
    const peers = matched && pool.status === 'peers';
    const checked = live || watch || close || peers;
    const historical = close || (peers && (pool.session === 'close' || pool.session === 'reference'));
    const delay = checked ? pool.validUntilMs - Date.now() : 0;
    const valid = checked && Number.isSafeInteger(pool.validUntilMs) && delay > 0 && (historical || delay <= 180000);
    const seen = new Set([order.code]);
    let count = 0;
    let eligible = 0;
    if (!expired && valid && present(pool.asOf) && Array.isArray(pool.rows)) {
      for (const row of pool.rows) {
        if (!row || typeof row.code !== 'string' || !/^\d{6}$/.test(row.code) ||
            seen.has(row.code) || ![row.name, row.sector, row.advantage].every(present)) continue;
        seen.add(row.code);
        if (showAlternativeRow(content,row,pool.status)) eligible++;
        if (++count === 2) break;
      }
    }
    if (count) {
      const summary = document.createElement('p');
      summary.className = 'alternative-conclusion';
      summary.textContent = eligible ? '本轮有 ' + eligible + ' 只可复核入场' : '本轮暂无通过入场核验的备选';
      content.prepend(summary);
      const basis = peers ? '同业历史风险比较' : close ? '收盘观察' : watch ? '盘中同期比较' : '盘中同分钟比较';
      addText(content, 'small', basis + ' · ' + dateText(pool.asOf)).className = 'alternative-stamp';
      if (watch && present(pool.reason)) addText(content,'small',shortReportText(pool.reason) || pool.reason).className = 'alternative-stamp';
    } else {
      addText(content, 'p', expired || (checked && !valid) ? '备选依据已过期或缺少有效时限，请用最新行情复核。' :
        matched && pool.status === 'none' && present(pool.reason) ? pool.reason : '同口径的比较数据不足，暂无可核实的备选股。');
    }
    if (typeof window.AndroidHost?.requestPickPoolCache === 'function') {
      const link = addText(panel, 'button', '查看选股中心 ›');
      link.type = 'button';
      link.className = 'note-link';
      link.hidden = count > 0 && !data.meta.orderAlternativeBasis;
      link.addEventListener('click', () => {
        comparisonRefresh = expired ? null : {data,order,rotation,panel};
        marketReturnReport = true;
        openMarketView(true);
        id('returnToOrderReport').hidden = false;
      });
    }
    if (count) {
      panel.dataset.until = String(pool.validUntilMs);
      if (delay < 2147483647) setTimeout(expireOrderAlternatives, delay + 1);
    }
    if (!expired && present(rotation?.holdingPlan)) addText(panel, 'p', rotation.holdingPlan);
  }

  function refreshUpdatedComparison() {
    const ctx = comparisonRefresh;
    if (page !== 'result' || !ctx?.updated || ctx.panel !== id('orderAlternatives')) return;
    const basis = ctx.data.meta.orderAlternativeBasis;
    ctx.updated = false;
    if (typeof window.AndroidHost?.refreshScreenshotAlternatives !== 'function') return;
    ctx.request = ++comparisonSequence;
    try { window.AndroidHost.refreshScreenshotAlternatives(JSON.stringify(basis), ctx.request); }
    catch (_) { ctx.request = 0; }
  }

  window.OrderAlternatives = {
    poolUpdated(day) {
      const ctx = comparisonRefresh;
      const basis = ctx?.data.meta.orderAlternativeBasis;
      if (!basis || !/^\d{4}-\d{2}-\d{2}$/.test(day) || basis.date !== day || basis.targetCode !== ctx.order.code ||
          ctx.panel !== id('orderAlternatives')) return;
      ctx.updated = true;
      refreshUpdatedComparison();
    },
    receive(request, result) {
      const ctx = comparisonRefresh;
      if (!ctx?.request || ctx.request !== request || page !== 'result' || ctx.panel !== id('orderAlternatives')) return;
      ctx.request = 0;
      const {data,order,rotation,panel} = ctx;
      const basis = data.meta.orderAlternativeBasis;
      if (!result || result.targetCode !== order.code || shanghaiDateOf(result.asOf) !== basis.date) return;
      if (result.status === 'close') {
        if (!Number.isSafeInteger(result.validUntilMs) || Date.now() >= result.validUntilMs) return;
      } else if (result.status === 'none') {
        const previous = data.meta.orderAlternatives;
        if (previous?.status === 'peers' && Number(panel.dataset.until) > Date.now()) return;
      } else return;
      data.meta.orderAlternatives = result;
      showOrderAlternatives(panel.parentNode,data,order,false,rotation,panel);
    }
  };

  function expireOrderSector() {
    if (sectorExpiry && Date.now() >= sectorExpiry.until && sectorExpiry.panel === id('orderSector')) sectorExpiry.paint(true);
  }

  function showOrderSector(parent,data,order,checks,expired) {
    const panel = document.createElement('section');
    panel.id = 'orderSector';
    parent.appendChild(panel);
    function paint(refresh = false) {
      clearTimeout(sectorExpiry?.timer);
      sectorExpiry = null;
      const now = Date.now();
      if (refresh) {
        checks = window.ReportChecks.forReport(data,order);
        const grid = id('reportChecks');
        if (grid?.parentNode === parent) showChecks(parent,checks,expired,grid);
      }
      const assessment = window.ReportChecks.sectorAssessment(data.meta,order,checks,expired,now);
      panel.replaceChildren();
      addText(panel,'h3',present(assessment.name) ? '所属板块 · ' + assessment.name : '所属板块');
      addText(panel,'p',assessment.summary);
      if (present(assessment.detail)) addText(panel,'small',assessment.detail).className = 'alternative-stamp';
      const delay = assessment.validUntilMs - now;
      if (Number.isSafeInteger(assessment.validUntilMs) && delay > 0 && delay < 2147483647)
        sectorExpiry = {until:assessment.validUntilMs,panel,paint,timer:setTimeout(expireOrderSector,delay + 1)};
    }
    paint();
  }

  function expireTradePoint() {
    const box = id('orderTradePoint');
    if (!box?.dataset.until || Date.now() < Number(box.dataset.until)) return;
    delete box.dataset.until;
    box.replaceChildren();
    addText(box,'h3',box.dataset.label + ' · 待更新');
    addText(box,'p','行情已过期，请用最新数据重新核对。');
  }

  function pointForOrder(point,order) {
    return point && /^\d{6}$/.test(order.code || '') && ['买入','卖出'].includes(order.side) &&
      point.code === order.code && point.side === order.side;
  }

  function showTradePoint(parent,meta,order,blocked,expired) {
    const buy = order.side === '买入';
    if (!buy && order.side !== '卖出') return;
    const label = buy ? '买点' : '卖点';
    const box = document.createElement('section');
    box.id = 'orderTradePoint';
    box.dataset.label = label;
    parent.appendChild(box);
    const p = meta.tradePoint;
    const matched = pointForOrder(p,order);
    if (expired || (!blocked && matched && (p.validUntilMs != null || p.state === 'conditional' || present(p.price)) &&
        (!Number.isSafeInteger(p.validUntilMs) || p.validUntilMs <= Date.now()))) {
      box.dataset.until = '0';
      expireTradePoint();
      return;
    }
    if (blocked || (matched && p.state === 'blocked')) {
      addText(box,'h3',label + ' · 本次无' + label);
      if (!blocked && present(p.trigger || p.headline)) addText(box,'p',p.trigger || p.headline);
      return;
    }
    if (!matched || !['conditional','watch'].includes(p.state)) {
      addText(box,'h3',label + ' · 待核实');
      const unknown = matched && [p.headline,p.trigger].filter(present).join(' · ');
      addText(box,'p',unknown || '缺少可核实的价格和触发条件。');
      return;
    }
    const title = present(p.headline) ? p.headline : (p.state === 'conditional' ? '按条件复核' : '仅观察');
    addText(box,'h3',label + ' · ' + title);
    const condition = [p.price,p.trigger].filter(present).join(' · ');
    if (condition) addText(box,'p',condition);
    const review = [p.trend,p.timing].filter(present).join(' · ');
    if (review) addText(box,'p',review);
    if (present(p.invalidation)) addText(box,'small','失效条件 · ' + p.invalidation).className = 'alternative-stamp';
    if (Number.isSafeInteger(p.validUntilMs)) {
      box.dataset.until = String(p.validUntilMs);
      const delay = p.validUntilMs - Date.now();
      if (delay < 2147483647) setTimeout(expireTradePoint,Math.max(delay+1,1));
    }
  }

  function showDecision(data, order, rotation, actions, checks, expired) {
    const {advice,meta} = data;
    const strategy = advice.strategy;
    const qty = strategy?.shares, cap = strategy?.upperBoundShares;
    const sections = id('analysisSections');
    const title = expired ? '行情已过期，请重新分析' : strategy?.decision || advice.decisionTitle ||
      (meta.screenshotReview ? (order.side || '委托') + '判断' : '委托分析');
    id('reportTitle').textContent = title;
    const reason = id('analysisSummary');
    const hasPoint = pointForOrder(meta.tradePoint,order);
    const blocked = (meta.screenshotReview || hasPoint) && order.side === '买入' && checks.find(row => row.label === '历史活跃度' && row.status === 'fail');
    const stock = meta.trends?.stock;
    const stockLabel = stock?.code === order.code && present(stock?.name) ? stock.name : '原股';
    const failed = checks.find(row => row.status === 'fail');
    const summary = advice.summary !== advice.sizing && advice.summary !== rotation?.summary ? shortReportText(advice.summary) : '';
    reason.textContent = expired ? '原判断所用的行情已过期。' : blocked ? stockLabel + '未过活跃度门槛。' + blocked.detail :
      (strategy && failed && shortReportText(failed.detail)) || summary ||
      shortReportText(strategy?.quantity) || shortReportText(failed?.detail) || '本笔建议的依据见下方检查项。';
    reason.hidden = false;
    const reportCard = id('gptReport');
    const isGo = !expired && !rotation && Number.isSafeInteger(qty) && qty > 0;
    reportCard.className = 'card gpt-report ' + (expired ? 'report-expired' : isGo ? 'report-go' : 'report-hold');
    const decision = document.createElement('div');
    decision.className = 'decision-line';
    const shares = Number.isSafeInteger(qty) && qty >= 0;
    const upper = Number.isSafeInteger(cap) && cap > 0;
    const size = expired ? '股数待重新核实' : rotation ? '原单新增 0 股' : shares ? (qty === 0 ? '建议执行 ' : '建议复核 ') + qty + ' 股' :
      upper ? '股数待核实 · 测算上限 ' + cap + ' 股' : '建议股数待核实';
    const kpiRow = document.createElement('div');
    kpiRow.className = 'decision-kpis';
    addText(kpiRow,'strong',size).className = 'decision-quantity';
    if (!expired && shares && upper) addText(kpiRow,'small','调整后上限 ' + cap + ' 股').className = 'decision-cap';
    if (!expired && validPayoff(meta.orderPayoff)) {
      addText(kpiRow, 'span', '盈亏比 ' + meta.orderPayoff.ratio.toFixed(2) + '∶1').className =
        'decision-pill ' + (meta.orderPayoff.qualified ? 'pill-ok' : 'pill-warn');
    }
    if (!expired && strategy?.phase) {
      addText(kpiRow, 'span', strategy.phase).className = 'decision-pill';
    }
    decision.appendChild(kpiRow);
    const next = expired ? '用最新行情重新核对这笔委托。' : blocked ? '原股出现符合活跃度门槛的单日涨幅后，再核对买入条件。' :
      nextReview(strategy?.nextCheck) || nextReview(strategy?.timing) ||
      nextReview(actions[0]) || '核实委托条件后，再评估这笔交易。';
    addText(decision,'p','下次复核 · ' + next).className = 'decision-next';
    sections.appendChild(decision);
    if (meta.screenshotReview && order.side === '买入') showOrderSector(sections,data,order,checks,expired);
    if (meta.screenshotReview || hasPoint) showTradePoint(sections,meta,order,blocked,expired);
    if (meta.screenshotReview && (meta.orderAlternatives || !rotation)) showOrderAlternatives(sections,data,order,expired,rotation);
    else if (rotation && !expired) showRotation(sections,rotation,false);
    window.OrderMarketMetrics?.render(sections,meta,order,expired);
    if (meta.journalFailed) addText(sections, 'p', '本机未能保存这次建议，可先记录当前结论。');
    showChecks(sections,checks,expired);
  }

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && currentDecision && Date.now() >= currentDecision.until) currentDecision.expire();
    if (!document.hidden) expireOrderAlternatives();
    if (!document.hidden) expireOrderSector();
    if (!document.hidden) expireTradePoint();
  });

  function renderReport(data) {
    const {advice, meta} = data;
    const fromImage = meta.screenshotReview === true;
    const order = (fromImage ? meta.imageOrder : submittedOrder) || {};
    const side = order.side;
    const rotation = side === '卖出' ? null : advice.strategy?.rotation || advice.rotation;
    const rotationCopy = text => rotation && (text === rotation.summary || text === rotation.holdingPlan);
    const actions = rotation ? advice.actions.filter(text => !rotationCopy(text)) : advice.actions;
    const direction = side === '买入' || side === '卖出' ? side : '';
    const checks = window.ReportChecks.forReport(data,order);
    const sections = id('analysisSections');
    clearTimeout(decisionTimer);
    currentDecision = null;
    sections.replaceChildren();
    id('analysisMeta').replaceChildren();
    id('analysisState').hidden = true;
    id('gptReport').hidden = false;
    const until = reportDeadline(meta,advice,rotation,side);
    const expire = () => {
      clearTimeout(decisionTimer);
      clearTimeout(reportExpiryTimer);
      currentDecision = null;
      const existingWhatIf = id('portfolioWhatIf');
      const savedWhatIf = existingWhatIf ? {
        open: existingWhatIf.open,
        assets: id('whatIfAssets')?.value || '',
        sector: id('whatIfSector')?.value || ''
      } : null;
      sections.replaceChildren();
      id('analysisMeta').replaceChildren();
      showDecision(data,order,rotation,actions,checks,true);
      window.PortfolioWhatIf.render(sections, order, meta, null, null, savedWhatIf);
    };
    if (until <= Date.now()) { expire(); return; }
    if (Number.isFinite(until)) {
      currentDecision = {until,expire};
      decisionTimer = setTimeout(expire,until - Date.now() + 1);
    }
    showDecision(data,order,rotation,actions,checks,false);
    window.PortfolioWhatIf.render(sections, order, meta, advice.strategy, rotation);
    if (meta.trends || meta.intradayVolume || meta.orderPayoff) {
      renderPriceRuler(sections, meta.trends, meta.intradayVolume, meta.marketPrice, meta.orderPayoff);
    }
    if (present(advice.priceLevels) || present(advice.nextDayPlan) || present(advice.marketOutlook)) {
      const quickBox = document.createElement('div');
      quickBox.className = 'quick-outlook-grid';
      renderOutlookCard(quickBox, '关键买卖参考点', advice.priceLevels, 'levels');
      renderOutlookCard(quickBox, '下一交易日预案', advice.nextDayPlan, 'nextday');
      renderOutlookCard(quickBox, '大盘走势推演', advice.marketOutlook, 'market');
      sections.appendChild(quickBox);
    }
    const evidence = document.createElement('details');
    evidence.id = 'reportEvidence';
    evidence.className = 'report-detail';
    addText(evidence, 'summary', '查看详细依据、行情与预案');
    sections.appendChild(evidence);
    if (advice.strategy) showTradeStrategy(evidence, {...advice.strategy,rotation:null}, meta.marketAsOf);
    else {
      if (present(advice.sizing)) renderSizing(advice.sizing,evidence);
      if (actions.length) reportSection(direction ? direction + '前可做的事' : '提交前可做的事', actions);
    }
    if (meta.activityScreen) renderActivityScreen(evidence, meta.activityScreen);
    if (meta.orderPayoff) {
      addText(evidence, 'h3', '本单收益与风险情景');
      renderPayoff(evidence, meta.orderPayoff);
    }
    if (present(meta.screenerSummary)) reportSection('当前股票的量价证据', meta.screenerSummary);
    if (present(meta.orderComparison?.summary)) reportSection('本轮回撤修复与成交', meta.orderComparison.summary);
    if (meta.trends && meta.trends.reboundWindow && present(meta.trends.reboundWindow.summary))
      reportSection('回落与修复期对照', meta.trends.reboundWindow.summary);
    if (meta.monthlyLinkage && meta.monthlyLinkage.state === 'ready' && present(meta.monthlyLinkage.observation))
      reportSection('联动同行的当日表现', meta.monthlyLinkage.observation);
    const recentBuy = meta.monthlyLinkage && meta.monthlyLinkage.state === 'ready' && recentLinkedBuyText(meta.monthlyLinkage.recentLinkedBuy);
    if (recentBuy) reportSection('本笔与近期买入的共同风险', recentBuy);
    if (meta.marketRadar) {
      const context = evidence;
      if (present(meta.sectorSummary)) reportSection('当前股票所属板块', meta.sectorSummary, context);
      if (!present(meta.screenerSummary) && present(meta.relativeStrengthSummary)) reportSection('当前股票相对强弱', meta.relativeStrengthSummary, context);
      if (present(meta.sectorBuyingSummary)) reportSection('近期同板块买入', meta.sectorBuyingSummary, context);
      const box = document.createElement('div');
      box.className = 'radar-report';
      context.appendChild(box);
      renderRadar(box, meta.marketRadar, 'report');
    }
    if (meta.trends || meta.intradayVolume) {
      renderTrendOverview(evidence, meta.trends, meta.intradayVolume);
    }
    renderOutlookCard(evidence,'大盘走势推演', advice.marketOutlook, 'market');
    renderOutlookCard(evidence,'关键买卖参考点', advice.priceLevels, 'levels');
    renderOutlookCard(evidence,'下一交易日预案', advice.nextDayPlan, 'nextday');
    if (present(meta.screenerSummary) && present(meta.relativeStrengthSummary)) reportSection('相对表现与历史样本', meta.relativeStrengthSummary, evidence);
    if (meta.monthlyLinkage) renderMonthlyLinkage(evidence, meta.monthlyLinkage, true);
    if (advice.strategy) {
      if (advice.summary !== advice.sizing && !rotationCopy(advice.summary)) reportSection('综合判断', advice.summary, evidence);
      if (present(advice.sizing)) reportSection('计划与仓位', advice.sizing, evidence);
      if (actions.length) reportSection('核对事项', actions, evidence);
    } else if (id('analysisSummary').textContent !== advice.summary && !rotationCopy(advice.summary) && advice.summary !== advice.sizing) {
      reportSection('综合判断', advice.summary, evidence);
    }
    if (meta.orderVsQuote && present(meta.orderVsQuote.description)) {
      reportSection('委托与报价', meta.orderVsQuote.description + ' ' + dateText(meta.orderVsQuote.asOf), evidence);
    }
    reportSection(present(advice.sector) ? '个股与大盘行情' : fromImage ? '行情、板块与同业对照' : '行情依据', advice.market, evidence);
    renderTechnicalEvidence(meta.trends, meta.intradayVolume, evidence);
    if (present(advice.sector)) reportSection('板块适宜性、联动与同业备选', advice.sector, evidence);
    renderPeerHistory(meta.peerHistory, fromImage ? meta.imageOrder && meta.imageOrder.code : clean(id('code').value), evidence);
    if (present(advice.backdrop)) reportSection('外围与近期事件的影响', advice.backdrop, evidence);
    reportSection('与历史操作对照', advice.history, evidence);
    if (meta.realizedPerformance && meta.realizedPerformance.all) {
      reportSection('券商已实现净盈亏', realizedText(meta.realizedPerformance.all), evidence);
    }
    reportSection('分析局限', advice.limitations, evidence);
    const provenance = document.createElement('details');
    provenance.className = 'report-detail';
    addText(provenance, 'summary', '查看来源与时间');
    id('analysisMeta').appendChild(provenance);
    addText(provenance, 'p', '模型 ' + meta.model + ' · 生成于 ' + dateText(meta.generatedAt));
    if (meta.reusedImage === true) addText(provenance, 'p', '已复用本次分享的识图结果。此次重查仅请求生成建议。');
    [[meta.imageUsage, '识图'], [meta.reviewUsage, '分析']].forEach(function (pair) {
      const usage = pair[0];
      if (usage && Number.isSafeInteger(usage.input) && Number.isSafeInteger(usage.output)) {
        addText(provenance, 'p', pair[1] + '用量 · 输入 ' + usage.input + '，输出 ' + usage.output + ' token');
      }
    });
    addText(provenance, 'p', '行情来源 ' + (meta.marketSource || '未提供') + ' · ' + dateText(meta.marketAsOf) +
      (meta.marketFreshness ? ' · ' + meta.marketFreshness : ''));
    if (present(meta.sectorSummary)) addText(provenance, 'p', '板块与同业数据 · ' + meta.sectorSummary);
    if (present(meta.linkageSummary)) {
      addText(provenance, 'p', '板块联动 · ' + meta.linkageSummary);
      if (meta.linkageSummary.includes('相关') && !meta.linkageSummary.includes('因果')) {
        addText(provenance, 'p', '相关系数衡量区间内日涨跌的同步程度。判断因果关系还需其他证据。');
      }
    }
    if (present(meta.backdropSummary)) addText(provenance, 'p', '外围与近期事件 · ' + meta.backdropSummary);
    if (meta.backdrop) renderBackdrop(provenance, meta.backdrop);
    const range = meta.historyStart && meta.historyEnd ? ' · ' + dateText(meta.historyStart) + ' 至 ' + dateText(meta.historyEnd) : '';
    const source = present(meta.historySource) ? ' · ' + meta.historySource : '';
    addText(provenance, 'p', '纳入的成交记录 ' + meta.historyCount + ' 笔' + source + range);
    addText(provenance, 'p', '股票笔记 · ' + (meta.notesStatus || '本次未提供笔记匹配信息'));
  }

  function jointDownText(row) {
    const days = row.marketDownN, both = row.bothDownN;
    if (!Number.isInteger(days) || days < 0 || days > row.n) return '';
    if (days < 12) return ' · 沪深300下跌样本仅 ' + days + ' 天';
    if (!Number.isInteger(both) || both < 0 || both > days) return '';
    return ' · 沪深300下跌的 ' + days + ' 天中，双方同跌 ' + both + ' 天';
  }

  function recentLinkedBuyText(row) {
    if (!row || !Number.isInteger(row.n) || row.n < 48 || row.n > 60 || !(row.r >= 0.45 && row.r <= 1) ||
        !Number.isFinite(row.r) || !present(row.name) || !/^\d{6}$/.test(row.id) || !/^\d{4}-\d{2}-\d{2}$/.test(row.date)) return '';
    return '券商明细显示 ' + row.date + ' 买入过' + row.name + '（' + row.id + '）。与本股的样本相关 +' +
      row.r.toFixed(2) + '，共 ' + row.n + ' 天' + jointDownText(row) + '。若仍持有，买入前合并核对两笔的仓位和可承受损失。';
  }

  function renderMonthlyLinkage(parent, data, skipObservation = false) {
    if (!parent || !data) return;
    addText(parent, 'h3', '月度联动');
    if (data.state !== 'ready' && data.state !== 'stale') {
      addText(parent, 'p', (data.month ? data.month + ' 版 · ' : '') + (data.reason || '暂无可核实的联动数据。'));
      return;
    }
    const label = (data.stockName || '') + ' ' + data.stockCode;
    addText(parent, 'p', label + ' · ' + data.sectorName + ' · ' + data.month + ' 版' +
      (data.state === 'stale' ? '（本月待更新，仅供历史复盘）' : ''));
    addText(parent, 'p', data.start + ' 至 ' + data.asOf + ' · 日收益已扣除' + (data.market || '沪深300') + '的线性影响' +
      (data.membershipDate ? ' · 行业成分取自 ' + data.membershipDate : ''));
    const signed = (n, digits) => (n > 0 ? '+' : '') + n.toFixed(digits);
    if (data.own && Number.isFinite(data.own.r)) {
      addText(parent, 'p', '个股与所属行业（剔除本股）　' + signed(data.own.r, 2) + '，' + data.own.n + ' 日，' +
        (data.own.stable ? (data.own.r > 0 ? '样本内正向' : '样本内反向') : '未达到样本门槛') + jointDownText(data.own) + '。');
    } else addText(parent, 'p', '个股与所属行业（剔除本股）缺少有效对照。');
    [['sectors', data.sectorName + '与其他行业'], ['peers', (data.stockName || '该股') + '与同行个股']].forEach(([key, title]) => {
      const group = Array.isArray(data[key]) ? data[key].filter(row => row && Number.isFinite(row.r) && Number.isInteger(row.n)) : [];
      if (!group.length) {
        addText(parent, 'p', title + '　样本内暂无达到门槛的配对。');
        return;
      }
      addText(parent, 'h4', title);
      if (key === 'sectors' && Number.isFinite(data.sectorChangePct) && present(data.sectorQuoteAsOf))
        addText(parent, 'p', data.sectorName + '指数 ' + dateText(data.sectorQuoteAsOf) + ' 涨跌 ' + signed(data.sectorChangePct, 2) + '%。下列当日涨跌也采用行业指数报价。');
      group.forEach(row => {
        const who = row.name + (key === 'peers' ? ' ' + row.id : '');
        const today = Number.isFinite(row.changePct) && present(row.quoteAsOf)
          ? ' · ' + dateText(row.quoteAsOf) + ' 涨跌 ' + signed(row.changePct, 2) + '%' : '';
        const historicalOnly = key === 'peers' && row.r < 0 ? ' · 仅供回看，交易判断不采用' : '';
        addText(parent, 'p', (row.r > 0 ? '样本内正向' : '样本内反向') + '　' + who + '　' + signed(row.r, 2) + '，' + row.n + ' 日' +
          jointDownText(row) + today + historicalOnly);
      });
      if (key === 'sectors' && data.checkedSectorQuotes && !group.some(row => Number.isFinite(row.changePct)))
        addText(parent, 'p', '本次未取得可对齐的行业指数报价。');
    });
    if (!skipObservation && data.state === 'ready') {
      if (present(data.observation)) addText(parent, 'p', data.observation);
      const recentBuy = recentLinkedBuyText(data.recentLinkedBuy);
      if (recentBuy) addText(parent, 'p', recentBuy);
    }
  }

  function renderSizing(text, sections) {
    addText(sections, 'h3', '操作仓位建议');
    const sentences = text.match(/[^。]+。?/g) || [text];
    const actionIndex = sentences.findIndex(s => /本次暂不新增|本次可执行卖出量为|本次暂卖|暂卖现有持股|按原计划的退出比例|首笔参考卖出|保守试仓参考|先核对买卖方向/.test(s));
    if (actionIndex < 0 || sentences.length < 2) {
      addText(sections, 'p', text);
      return;
    }
    addText(sections, 'p', sentences[actionIndex]);
    const details = document.createElement('details');
    details.className = 'sizing-details';
    addText(details, 'summary', '查看仓位计算与条件');
    sentences.forEach((s, i) => { if (i !== actionIndex) addText(details, 'p', s); });
    sections.appendChild(details);
  }

  function renderTrendOverview(sections, trends, minutes) {
    const table = document.createElement('table');
    table.className = 'peer-history trend-overview';
    table.createCaption().textContent = '大盘、板块与个股';
    const header = table.createTHead().insertRow();
    ['标的', '收盘与 5 日线', '近 5 分钟量比'].forEach(label => { addText(header, 'th', label).scope = 'col'; });
    const body = table.createTBody();
    const labels = {market: '大盘', sector: '板块', stock: '个股'};
    Object.keys(labels).forEach(function (key) {
      const daily = trends && trends[key], bar = minutes && minutes[key];
      const tr = body.insertRow();
      const name = addText(tr, 'th', (daily && daily.name) || (bar && bar.name) || labels[key]);
      name.scope = 'row';
      if (name.textContent !== labels[key]) addText(name, 'small', labels[key]);
      const position = daily && daily.available && present(daily.position);
      const signalText = position ? (daily.position === '持平' ? '与均线持平' : '在均线' + daily.position) : '待核实';
      const signal = addText(tr, 'td', signalText);
      if (position) {
        signal.className = daily.position === '上方' ? 'trend-up' : daily.position === '下方' ? 'trend-down' : 'trend-flat';
        const maNote = [daily.asOf || '', daily.direction];
        if (Number.isFinite(daily.ma20)) maNote.push('MA20 ' + Number(daily.ma20.toFixed(2)));
        addText(signal, 'small', maNote.filter(Boolean).join(' · '));
      }
      const hasBar = bar && bar.available && Number.isFinite(bar.slotVolumeRatio);
      const volume = addText(tr, 'td', hasBar ? bar.slotVolumeRatio.toFixed(2) + ' 倍' : '待核实');
      if (hasBar) {
        volume.className = bar.slotVolumeRatio >= 1 ? 'vol-active' : 'vol-quiet';
        const vwapNote = present(bar.vwapPosition) ? ' · ' + bar.vwapPosition : '';
        addText(volume, 'small', bar.asOf + ' · 前' + bar.referenceSessions + '日同期' + vwapNote);
      }
    });
    sections.appendChild(table);
  }

  function renderTechnicalEvidence(trends, minutes, parent) {
    if (!trends && !minutes) return;
    const facts = document.createElement('details');
    facts.className = 'backdrop-sources';
    addText(facts, 'summary', '核对大盘、板块与个股的均线和量能');
    const labels = {market: '大盘', sector: '板块', stock: '个股'};
    Object.keys(labels).forEach(function (key) {
      const day = trends && trends[key];
      const bar = minutes && minutes[key];
      addText(facts, 'h3', labels[key] + ' · ' + ((day && day.name) || (bar && bar.name) || '数据待核实'));
      if (day && day.available && Number.isFinite(day.ma5)) {
        addText(facts, 'p', day.asOf + ' 收盘 ' + day.close + '，5 日均线 ' + day.ma5 +
          '（' + day.direction + '），收盘位于均线' + day.position + '。');
        if (day.intraday && Number.isFinite(day.intraday.price)) {
          addText(facts, 'p', dateText(day.intraday.asOf) + ' 快照 ' + day.intraday.price +
            '，相对参考均线 ' + day.intraday.referenceMa5 + ' 为' + day.intraday.position + '。');
        }
        const vol = day.volume;
        addText(facts, 'p', vol && vol.available && Number.isFinite(vol.ratio)
          ? '当日成交量为之前 5 个完整交易日均量的 ' + vol.ratio.toFixed(2) + ' 倍。'
          : '完整日成交量对照暂缺。');
      } else addText(facts, 'p', (day && day.reason) || (trends && trends.reason) || '缺少已核实的日线。');
      if (bar && bar.available) {
        addText(facts, 'p', bar.asOf + (present(bar.source) ? ' · ' + bar.source : '') + ' · ' + bar.summary);
      } else addText(facts, 'p', (bar && bar.reason) || (minutes && minutes.reason) || '缺少同一时段的分时量。');
    });
    if (trends && present(trends.source)) addText(facts, 'p', trends.source);
    if (minutes && present(minutes.source)) addText(facts, 'p', minutes.source);
    parent.appendChild(facts);
  }

  function renderBackdrop(provenance, backdrop) {
    const facts = document.createElement('details');
    facts.className = 'backdrop-sources';
    addText(facts, 'summary', '查看外围收盘与事件来源');
    if (present(backdrop.coverage)) addText(facts, 'p', backdrop.coverage);
    const indices = Array.isArray(backdrop.indices) ? backdrop.indices.slice(0, 3) : [];
    indices.forEach(function (index) {
      if (!index || !present(index.name) || !present(index.asOf) || !Number.isFinite(index.changePct) || !Number.isFinite(index.close)) return;
      addText(facts, 'p', index.name + ' · 当地 ' + index.asOf + ' 收盘 ' + index.close + ' 点，较前收盘 ' +
        (index.changePct > 0 ? '+' : '') + index.changePct.toFixed(2) + '%');
    });
    const events = Array.isArray(backdrop.events) ? backdrop.events.slice(0, 6) : [];
    events.forEach(function (event) {
      if (!event || !present(event.title) || !present(event.source) || !present(event.publishedAt)) return;
      const row = document.createElement('div');
      row.className = 'market-event';
      addText(row, 'p', event.source + ' · ' + dateText(event.publishedAt));
      const official = /^https:\/\/data\.eastmoney\.com\/notices\/detail\/\d{6}\/AN\d{14,24}\.html$/.test(event.url) ||
        /^https:\/\/www\.federalreserve\.gov\/newsevents\/pressreleases\/monetary\d{8}[a-z]\.htm$/.test(event.url) ||
        /^https:\/\/www\.stats\.gov\.cn\/sj\/zxfb\/\d{6}\/t\d{8}_\d+\.html$/.test(event.url) ||
        /^https:\/\/www\.csrc\.gov\.cn\/csrc\/c\d+\/c\d+\/content\.shtml$/.test(event.url);
      if (official && window.AndroidHost && typeof window.AndroidHost.openMarketSource === 'function') {
        const link = addText(row, 'button', event.title);
        link.type = 'button';
        link.className = 'note-link';
        link.addEventListener('click', function () { window.AndroidHost.openMarketSource(event.url); });
      } else addText(row, 'p', event.title);
      facts.appendChild(row);
    });
    provenance.appendChild(facts);
  }

  function clearOrder() {
    awaitingImage = false;
    cancelScreenshotReview();
    setScreenshotStatus('');
    editedFields.clear();
    clearAnalysis();
    id('pairingCode').value = '';
    id('orderForm').reset();
    id('summaryOrder').textContent = '';
    id('summaryAmount').textContent = '';
    id('ruleResults').textContent = '';
    id('resultHeading').textContent = '';
    id('showImage').hidden = true;
    id('manualOrder').open = true;
    id('screenshotOrder').textContent = '';
    id('pickImage').textContent = '选择截图';
    id('shareStatus').textContent = emptyIntro;
    resetError('orderError');
    goTo('order', false);
  }

  function checkDiscovered(code, name) {
    if (page !== 'radar' || !/^\d{6}$/.test(code) || !present(name)) return;
    window.AndroidHost?.forgetShareForManualOrder?.();
    clearOrder();
    id('code').value = code;
    const label = id('manualStockName');
    label.textContent = name;
    label.dataset.code = code;
    label.hidden = false;
    id('shareStatus').textContent = '已带入所选股票。请选择委托方向，并核对价格和股数。';
    refreshOrder();
    id('orderTitle').focus();
  }

  function newShare(hasImage) {
    clearOrder();
    awaitingImage = true;
    id('shareStatus').textContent = '正在手机上识别委托字段。你可以直接用截图分析。';
    id('showImage').hidden = hasImage === false;
    id('manualOrder').open = hasImage === false;
    refreshScreenshotAction();
  }

  function canFillField(name) {
    if (editedFields.has(name)) return false;
    if (name === 'side') return !selectedValue('side');
    if (name === 'price' && id('market').checked) return false;
    return id(name).value === '';
  }

  function applySuggestions(fields) {
    const data = fields || {};
    const recognized = Object.keys(fieldLabels).filter(function (name) {
      if (name === 'side') return data.side === '买入' || data.side === '卖出';
      return typeof data[name] === 'string' && data[name] !== '';
    });
    const currentCode = clean(id('code').value);
    const differentStock = /^\d{6}$/.test(currentCode) && /^\d{6}$/.test(data.code) && currentCode !== data.code;
    const filled = differentStock ? [] : recognized.filter(canFillField);
    filled.forEach(function (name) {
      if (name === 'side') {
        document.querySelector('input[name="side"][value="' + data.side + '"]').checked = true;
      } else {
        id(name).value = data[name].slice(0, id(name).maxLength);
      }
    });
    return {recognized, differentStock, filled: filled.map(function (name) { return fieldLabels[name]; })};
  }

  function receiveFields(fields) {
    if (!awaitingImage) return;
    awaitingImage = false;
    const {recognized, filled, differentStock} = applySuggestions(fields);
    if (differentStock) {
      id('shareStatus').textContent = '手机读出的证券代码与当前证券代码不同，已保留当前委托。请对照原图核对。';
    } else if (recognized.length === 0) {
      id('shareStatus').textContent = '手机已读到文字，未能确定单笔委托信息。可直接用这张截图分析，或选择委托填写页、确认页的清晰原图。';
    } else {
      const status = [];
      if (filled.length) status.push('手机已填入' + filled.join('、') + '。');
      if (editedFields.size) status.push('已保留手动修改。');
      status.push('可直接用截图分析。');
      id('shareStatus').textContent = status.join('');
    }
    if (recognized.length < 4 || differentStock) id('pickImage').textContent = '选择原图重试';
    refreshOrder();
  }

  function shareFailed(hasImage, reason) {
    if (!awaitingImage) return;
    awaitingImage = false;
    id('showImage').hidden = hasImage === false;
    id('pickImage').textContent = '选择原图重试';
    if (reason === 'unreadable') {
      id('shareStatus').textContent = '收到了图片，但无法读取。请从相册选择委托截图原图重试。';
    } else if (hasImage === false) {
      id('shareStatus').textContent = '这次分享未取得单张截图。请从相册选择一张委托截图。';
    } else if (reason === 'noText') {
      id('shareStatus').textContent = '手机未识别到文字。可直接让 GPT 分析这张截图，或选择文字清晰的原图。';
    } else {
      id('shareStatus').textContent = '手机未能完成文字识别。可直接让 GPT 分析这张截图。';
    }
    if (id('showImage').hidden) id('manualOrder').open = true;
    refreshScreenshotAction();
  }

  function refreshScreenshotAction() {
    const button = id('reviewScreenshot');
    const hasImage = !id('showImage').hidden;
    const working = screenshotReviewState !== 'idle';
    button.hidden = !working && !hasImage;
    button.disabled = working;
    id('imageUploadNote').hidden = !hasImage || working;
    button.textContent = working ? 'GPT 正在分析截图…' :
      id('screenshotReviewStatus').classList.contains('error') ? '重新分析这张截图' : '直接用截图分析';
    id('setupNeeded').hidden = hasImage || !missingSetup();
    id('orderTitle').textContent = hasImage ? '委托截图分析' : '核对委托';
    id('manualToggle').hidden = !hasImage;
  }

  function setScreenshotStatus(message, failed = false) {
    const status = id('screenshotReviewStatus');
    status.classList.toggle('error', failed);
    status.hidden = !message;
    status.textContent = message;
    refreshScreenshotAction();
  }

  function cancelScreenshotReview() {
    if (screenshotReviewState === 'idle') return;
    screenshotReviewState = 'idle';
    window.AndroidHost.cancelScreenshotReview();
    refreshScreenshotAction();
  }

  function requestScreenshotReview() {
    if (page !== 'order' || id('reviewScreenshot').hidden || screenshotReviewState !== 'idle') return;
    try {
      if (!setup.hasKey) {
        setScreenshotStatus('请在右上角「设置」中保存手机 API Key，然后点“直接用截图分析”。');
        return;
      }
      screenshotReviewState = 'requested';
      setScreenshotStatus('');
      const value = key => rules[key] ? String(Number(rules[key])) : '';
      window.AndroidHost.reviewScreenshot(value('amount'), value('position'), value('lossBudget'), '');
    } catch (error) {
      screenshotReviewState = 'idle';
      setScreenshotStatus('未能打开截图分析，请重试。', true);
    }
  }

  function screenshotReviewStarted() {
    if (screenshotReviewState !== 'requested') return;
    screenshotReviewState = 'working';
    setScreenshotStatus('正在核对截图、行情和仓位。');
  }

  function screenshotReviewFinished(data, error) {
    if (screenshotReviewState !== 'working' && !(screenshotReviewState === 'requested' && error)) return;
    screenshotReviewState = 'idle';
    if (error || !validReport(data) || data.meta.screenshotReview !== true) {
      setScreenshotStatus(present(error) ? error.slice(0, 500) : '未取得完整的截图分析，请重试。', true);
      return;
    }
    setScreenshotStatus('');
    clearAnalysis();
    id('orderSummary').hidden = true;
    id('localDetails').hidden = true;
    id('resultTitle').textContent = '委托截图分析';
    const order = data.meta.imageOrder || {};
    const terms = [order.side, order.code].filter(present);
    if (Number.isFinite(order.price) || present(order.price)) terms.push(order.price + ' 元');
    if (Number.isFinite(order.quantity) || present(order.quantity)) terms.push(order.quantity + ' 股');
    id('screenshotOrder').textContent = terms.length ? '截图中读到的委托　' + terms.join(' · ') : '';
    id('screenshotOrder').hidden = !terms.length;
    renderReport(data);
    goTo('result', true);
  }

  function handleBack() {
    if (page === 'radar' && marketReturnReport) {
      goTo('result', true);
      if (currentDecision && Date.now() >= currentDecision.until) currentDecision.expire();
      expireOrderAlternatives();
      expireOrderSector();
      expireTradePoint();
      refreshUpdatedComparison();
      return true;
    }
    if (page === 'guide') {
      goTo('rules', false);
      id('openGuide').focus();
      return true;
    }
    if (page === 'order') {
      if (screenshotReviewState !== 'working') return false;
      cancelScreenshotReview();
      setScreenshotStatus('已停止本次截图分析。');
      return true;
    }
    id('pairingCode').value = '';
    goTo('order', true);
    return true;
  }

  id('openRules').addEventListener('click', openRules);
  id('openGuide').addEventListener('click', () => { goTo('guide', true); window.TradeGuide.open(); });
  id('guideBack').addEventListener('click', handleBack);
  id('returnToOrderReport').addEventListener('click', handleBack);
  if (id('tabOrder')) id('tabOrder').addEventListener('click', () => {
    if (page === 'order') window.scrollTo(0, 0);
    else goTo('order', true);
  });
  if (id('tabPicks')) id('tabPicks').addEventListener('click', () => openMarketView(true));
  if (id('tabRadar')) id('tabRadar').addEventListener('click', openMarketRadar);
  if (id('tabJournal')) id('tabJournal').addEventListener('click', openJournal);
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) clearTimeout(radarRefreshTimer);
    else if (page === 'radar') refreshRadar();
  });
  id('radarRefresh').addEventListener('click', refreshRadar);
  id('marketAlerts').addEventListener('change', function () {
    try { window.AndroidHost.setMarketAlerts(this.checked); }
    catch (error) { marketAlertSettingsChanged(); }
  });
  id('journalMore').addEventListener('click', loadJournalPage);
  if (id('journalPeriodTabs')) {
    id('journalPeriodTabs').addEventListener('click', function (event) {
      const btn = event.target.closest('button[data-period]');
      if (btn) setJournalPeriod(btn.dataset.period, 0);
    });
  }
  if (id('journalPrevPeriod')) id('journalPrevPeriod').addEventListener('click', () => setJournalPeriod(journalPeriod, journalOffset - 1));
  if (id('journalNextPeriod')) id('journalNextPeriod').addEventListener('click', () => setJournalPeriod(journalPeriod, journalOffset + 1));
  if (id('journalResetPeriod')) id('journalResetPeriod').addEventListener('click', () => setJournalPeriod(journalPeriod, 0));
  if (id('journalAiBtn')) id('journalAiBtn').addEventListener('click', requestJournalAiReview);
  id('setupNeeded').addEventListener('click', openRules);
  id('modePhone').addEventListener('change', chooseMode);
  id('modeComputer').addEventListener('change', chooseMode);
  id('modelStandard').addEventListener('change', chooseReviewModel);
  id('modelAdvanced').addEventListener('change', chooseReviewModel);
  id('setKey').addEventListener('click', function () { deviceAction('configureKey'); });
  id('openApiBalance').addEventListener('click', function () { window.AndroidHost.openApiBilling('overview'); });
  id('openApiGrants').addEventListener('click', function () { window.AndroidHost.openApiBilling('grants'); });
  id('removeKey').addEventListener('click', function () { deviceAction('forgetKey'); });
  id('importHistory').addEventListener('click', function () { deviceAction('pickHistory'); });
  id('removeHistory').addEventListener('click', function () { deviceAction('clearHistory'); });
  id('phoneDone').addEventListener('click', handleBack);
  id('connect').addEventListener('click', openRules);
  id('pairingForm').addEventListener('submit', savePairing);
  id('retry').addEventListener('click', checkOrder);
  function openStockNote() {
    const code = clean(id('code').value);
    if (/^\d{6}$/.test(code)) window.AndroidHost.openStockNote(code);
  }
  id('openNoteOrder').addEventListener('click', openStockNote);
  id('openNoteResult').addEventListener('click', openStockNote);
  id('rulesForm').addEventListener('submit', saveRules);
  id('orderForm').addEventListener('submit', checkOrder);
  id('rulesBack').addEventListener('click', handleBack);
  id('resultBack').addEventListener('click', handleBack);
  function orderEdited(event) {
    const field = event.target;
    if (field.name === 'side') editedFields.add('side');
    if (field.id === 'market') editedFields.add('price');
    if (['code', 'price', 'quantity'].includes(field.id)) editedFields.add(field.id);
    if (page === 'result') goTo('order', false);
    resetError('orderError');
    refreshOrder();
  }
  id('orderForm').addEventListener('input', orderEdited);
  id('orderForm').addEventListener('change', orderEdited);
  id('market').addEventListener('change', function () { if (this.checked) id('price').value = ''; });
  id('pickImage').addEventListener('click', function () { window.AndroidHost.pickImage(); });
  id('reviewScreenshot').addEventListener('click', requestScreenshotReview);
  id('showImage').addEventListener('click', function () { window.AndroidHost.showImage(); });
  id('finish').addEventListener('click', function () { clearOrder(); window.AndroidHost.closeReview(); });
  window.tradeCheck = {
    newShare: newShare, receiveFields: receiveFields, shareFailed: shareFailed, handleBack: handleBack,
    screenshotReviewStarted, screenshotReviewFinished, openMarketRadar, marketRadarResult, marketAlertSettingsChanged, renderMonthlyLinkage,
    pickPoolResult: window.PickPool.receive,
    screenshotOutcomesResult: window.ScreenshotOutcomes?.receive,
    exposureAttributionResult: window.ExposureAttribution?.receive,
    journalCoachAiResult, journalPageResult, journalTradesResult, ledgerReviewStateResult: window.AccountReview.stateResult,
    checkDiscovered,
    clear: clearOrder, analysisDone: analysisDone, analysisFailed: analysisFailed, settingsChanged: settingsChanged,
    tzzbChanged: () => {
      if (page === 'rules' || !window.AndroidHost?.requestJournalPage) window.TzzbPanel.render();
      if (page === 'journal') {
        window.ExposureAttribution?.ledgerChanged();
        if (journalPending?.kind === 'first') accountChangedDuringLoad = true;
        else window.AccountReview.refresh();
      }
    },
    ledgerUpdated: () => {
      if (journalAiInflight) window.AndroidHost?.cancelJournalAi?.(journalAiInflight.id);
      journalAiInflight = null;
      journalAiCache.clear();
      if (page === 'order' || page === 'rules') readSetup();
      if (page === 'journal') refreshJournalData();
    },
    billingUnavailable: () => invalid('deviceError', '手机未能打开 OpenAI 账单页，请检查默认浏览器。')
  };
  loadRules();
  goTo('order', false);
})();
