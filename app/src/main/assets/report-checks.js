(function () {
  'use strict';

  const finite = Number.isFinite;
  const digits = value => typeof value === 'string' && /^\d{6}$/.test(value);
  const text = value => typeof value === 'string' ? value.trim() : '';
  const number = value => finite(value) ? String(Number(value.toFixed(2))) : '';
  const row = (label, status, detail, value) => value ? {label, status, detail, value} : {label, status, detail};
  const mark = yes => yes ? 'pass' : 'fail';
  const stamp = value => /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/.test(value)
    ? Date.parse(value.replace(' ','T') + ':00+08:00') : Date.parse(value);

  function timingRow(meta, strategy, buy) {
    if (strategy.expired === true)
      return row('交易时机','unknown','行情已过期，需用新报价重新核对。');
    const phase = text(strategy.phase) || ({
      '盘中快照':'连续竞价','收盘后快照':'收盘后','往日快照':'往日快照','午间快照':'午休',
      '开盘集合竞价快照':'开盘集合竞价','收盘集合竞价快照':'收盘集合竞价','开盘集合竞价后快照':'竞价后待开盘'
    })[meta.marketFreshness];
    if (['收盘后','往日快照','午休','竞价后待开盘'].includes(phase))
      return row('交易时机','fail',phase + (buy ? '，等下一可交易时段用盘中行情复核买点。' : '，在券商允许申报的时段复核卖单。'));
    const auction = ['开盘集合竞价','收盘集合竞价'].includes(phase);
    if (buy && auction) return row('交易时机','fail',phase + '，这套买入策略需等待连续竞价的完整价量数据。');
    const ready = buy ? strategy.buyReady : strategy.sellReady;
    if ((phase === '连续竞价' || auction) && typeof ready === 'boolean')
      return row('交易时机',ready ? 'pass' : 'unknown',ready ? phase + '，本次' + (buy ? '入场' : '卖出') + '时机条件已核验。'
        : text(strategy.timing) || '本单时机条件尚未确认，需用完整行情复核。');
    return row('交易时机','unknown',text(strategy.timing) || '本次报告缺少已核实的交易时机。');
  }

  function payoffRow(p, code, expired) {
    if (expired || !p || p.code && p.code !== code)
      return row('收益风险比','unknown',expired ? '行情已过期，需重新测算价格空间。' : '缺少本单可核实的目标价、入场价或失效价。');
    const {entry,stop,target,ratio,qualified} = p;
    if (p.available !== true || ![entry,stop,target,ratio].every(finite) || !(0 < stop && stop < entry && entry < target) ||
        typeof qualified !== 'boolean' || Math.abs(ratio - (target-entry)/(entry-stop)) > 1e-6 * Math.max(1,ratio) ||
        (qualified ? ratio < 2 - 1e-8 : ratio > 2 + 1e-8))
      return row('收益风险比','unknown',text(p.reason) || text(p.summary) || '价格空间待核实。');
    const display = !qualified && ratio.toFixed(2) === '2.00' ? '略低于 2' : ratio.toFixed(2);
    return row('收益风险比',mark(qualified),display + ' 倍，' + (qualified ? '达到' : '低于') + ' 2 倍价格空间门槛。' +
      (p.observationOnly === true ? '按' + (text(p.priceBasis).startsWith('截图输入价') ? '截图输入价' : '观察价') + '测算，入场价仍需确认。' : ''),display + ' 倍');
  }

  function buyRadarRow(meta, advice, code) {
    const radar = meta.marketRadar;
    const rotation = advice?.strategy?.rotation || advice?.rotation;
    if (!rotation && !['risk','rebound'].includes(radar?.state)) return null;
    const at = stamp(meta.generatedAt), scanAt = stamp(radar?.asOf);
    const fresh = radar?.live === true && radar.alertable === true && !radar.expired && !advice?.strategy?.expired &&
      scanAt <= at && at - scanAt < 180000 && at < radar.validUntilMs;
    if (radar?.state === 'risk')
      return fresh ? row('大盘风险','fail','大盘走弱信号已确认，本策略暂停新增仓位。') :
        row('大盘风险','unknown','走弱信号的有效时点待核，需刷新行情。');
    if (rotation && !advice?.strategy?.expired && !radar?.expired && at < rotation.validUntilMs &&
        (!radar || fresh))
      return row('反弹候选资格','fail','本次反弹筛选未核实原股符合入围条件，暂停这笔新增。');
    if (!fresh || radar.reboundRuleVersion !== 4)
      return row('反弹候选资格','unknown','需核对本轮有效的板块和个股名单。');
    const stock = Array.isArray(radar.stocks) && radar.stocks.find(s => s?.code === code && s.leaderQualified === true && at < s.validUntilMs);
    const group = stock && Array.isArray(radar.sectors) && radar.sectors.find(g => g?.code === stock.sectorCode && g.earlyStabilized === true &&
      at < g.validUntilMs && g.participation?.sectorCode === g.code);
    if (group && stock.volumeRatio >= 1 && stock.payoff?.ratio >= 2)
      return row('反弹候选资格','pass','原股已进入本轮先企稳板块的量价领涨候选。');
    return row('反弹候选资格','unknown','原股的有效入围依据待核实。');
  }

  function activityRow(a, code) {
    if (a?.code === code) {
      const six = finite(a.max6Pct) && a.max6Pct > 8, two = finite(a.max2Pct) && a.max2Pct > 5;
      if (a.state === 'pass' && (six || two))
        return row('历史活跃度','pass',six ? '近 6 个月最高单日涨幅 ' + number(a.max6Pct) + '%，超过 8%。' :
          '近 2 个月最高单日涨幅 ' + number(a.max2Pct) + '%，超过 5%。','+' + number(six ? a.max6Pct : a.max2Pct) + '%');
      if (a.state === 'block' && finite(a.max6Pct) && finite(a.max2Pct) && !six && !two &&
          a.sessions6 > 0 && a.sessions6 === a.expected6 && a.sessions2 > 0 && a.sessions2 === a.expected2)
        return row('历史活跃度','fail','近 6 个月无单日涨幅超过 8%，近 2 个月也无单日涨幅超过 5%。');
    }
    return row('历史活跃度','unknown','核对近 6 个月与近 2 个月的单日收盘涨幅。');
  }

  function trendRows(trends, code, sectorCode) {
    if (!trends || trends.stock?.code !== code) return [];
    const rows = [];
    for (const [key,name] of [['market','大盘'],['sector','板块'],['stock','个股']]) {
      const t = trends[key];
      if (!t) continue;
      const label = name + '五日趋势';
      if (t.available !== true || !t.asOf || t.asOf !== trends.asOf || (key === 'sector' && sectorCode && t.code !== sectorCode) ||
          !['上方','下方','持平'].includes(t.position) || !['向上','向下','走平'].includes(t.direction) || !(finite(t.ma5) && t.ma5 > 0)) {
        rows.push(row(label,'unknown',text(t.reason) || '缺少同一交易日的收盘价和五日线。'));
        continue;
      }
      const position = t.position === '持平' ? '收盘与五日线持平' : '收盘在五日线' + t.position;
      rows.push(row(label,mark(t.position === '上方' && t.direction === '向上'),
        t.asOf + ' ' + position + '，五日线 ' + number(t.ma5) + '，方向' + t.direction + '。','MA5 ' + number(t.ma5)));
    }
    return rows;
  }

  function recoveryRow(label, p, subject, reference) {
    if (!p) return null;
    if (!subject || !reference || p.subjectCode && p.subjectCode !== subject || p.referenceCode && p.referenceCode !== reference)
      return row(label,'unknown','标的或参照代码待核对。');
    if (p.available !== true || p.subjectCode !== subject || p.referenceCode !== reference ||
        ![p.subject?.recoveredPct,p.subject?.reboundPct,p.reboundGapPp].every(finite))
      return row(label,'unknown',text(p.reason) || '共同回撤窗口或可比价格待核实。');
    const recovered = p.subject.recoveredPct, gap = p.reboundGapPp;
    const relative = gap === 0 ? '与参照持平' : '较参照' + (gap < 0 ? '落后 ' : '领先 ') + number(Math.abs(gap)) + ' 个百分点';
    return row(label,mark(p.subject.reboundPct > 1e-8 && recovered >= 50 - 1e-8 && gap > 1e-8),
      '收回前期跌幅 ' + number(recovered) + '%，反弹' + relative + '。只影响候选排序。','收回 ' + number(recovered) + '%');
  }

  function sellableRow(order) {
    const {sellableShares,heldShares,quantity} = order;
    if (Number.isSafeInteger(heldShares) && heldShares >= 0 && Number.isSafeInteger(sellableShares) && sellableShares > heldShares)
      return row('可卖股数','unknown','持仓股数与可卖余额不一致，请以券商当前记录复核。');
    if (sellableShares === 0 || heldShares === 0) return row('可卖股数','fail','当前可卖 0 股。','0 股');
    if (!Number.isSafeInteger(sellableShares) || sellableShares < 0) return row('可卖股数','unknown','需核对券商显示的本股可卖股数。');
    if (!Number.isSafeInteger(quantity) || quantity < 1) return row('可卖股数','unknown','可卖 ' + sellableShares + ' 股，拟卖数量待确认。');
    return row('可卖股数',mark(quantity <= sellableShares),'拟卖 ' + quantity + ' 股，当前可卖 ' + sellableShares + ' 股。',sellableShares + ' 股');
  }

  function sectorRepairBasis(meta, comparison, daily, now) {
    const r = comparison?.sectorRecovery, benchmark = comparison?.benchmarkCode;
    const name = benchmark === '000300' ? '沪深300' : benchmark === '399317' ? '国证A指' : '';
    if (!name || r?.available !== true || r.subjectCode !== comparison.sectorCode ||
        r.referenceCode !== benchmark || r.marketCode !== benchmark ||
        !Number.isSafeInteger(r.asOfMs) || !Number.isSafeInteger(r.referenceAsOfMs)) return null;
    const from = Math.min(r.asOfMs,r.referenceAsOfMs), to = Math.max(r.asOfMs,r.referenceAsOfMs);
    const cutoff = stamp(comparison.asOf);
    if (from <= 0 || to > now || to - from >= 180000 || !finite(cutoff) || cutoff > now) return null;
    if (comparison.basis === '已完成收盘' && from === to && cutoff === from && cutoff === stamp(daily + 'T15:00:00+08:00'))
      return {at:from, name, close:true};
    if (comparison.basis === '盘中快照' && Math.abs(cutoff - from) < 180000 && Math.abs(stamp(meta.marketAsOf) - from) < 180000 && now < from + 180000)
      return {at:from, name, until:from + 180000};
    return null;
  }

  function sectorAssessment(meta, order, checks, expired, now = Date.now()) {
    const boardId = code => typeof code === 'string' && /^BK\d{4,6}$/.test(code);
    const code = order?.code;
    const trends = digits(code) && meta.trends?.stock?.code === code ? meta.trends : null;
    const trend = trends?.sector;
    const comparison = digits(code) && meta.orderComparison?.code === code ? meta.orderComparison : null;
    const trendCode = boardId(trend?.code) ? trend.code : '';
    const comparedCode = boardId(comparison?.sectorCode) ? comparison.sectorCode : '';
    if (trendCode && comparedCode && trendCode !== comparedCode)
      return {name:'',summary:'行业代码未对齐，板块趋势与修复强弱待核。'};
    const name = (trendCode && text(trend.name)) || (comparedCode && text(comparison.sectorName));
    if (expired) return {name,summary:'本次行情已过期，板块趋势待复核。'};
    const get = label => checks.find(item => item.label === label);
    const trendState = trendCode && get('板块五日趋势')?.status;
    const quoted = stamp(meta.marketAsOf);
    const deadlines = [], details = [];
    const basis = comparedCode && sectorRepairBasis(meta,comparison,trends?.asOf,now);
    const repair = get('板块修复加分项'), repairState = basis && repair?.status;
    if (repairState === 'pass' || repairState === 'fail') {
      const at = new Date(basis.at + 8 * 3600000).toISOString().slice(5,16).replace('T',' ');
      details.push(at + (basis.close ? ' 收盘' : '') + ' · 对比' + basis.name + '，' + repair.detail.replace('只影响候选排序。',''));
      if (basis.until) deadlines.push(basis.until);
    }
    const sample = comparison?.boardParticipation;
    const broad = comparedCode && sample?.sectorCode === comparedCode && Number.isSafeInteger(sample.asOfMs) &&
      Number.isSafeInteger(sample.validUntilMs) && sample.asOfMs <= now && now < sample.validUntilMs &&
      sample.validUntilMs <= sample.asOfMs + 180000 && Math.abs(sample.asOfMs - quoted) < 180000 &&
      Number.isSafeInteger(sample.stable) && Number.isSafeInteger(sample.verified) &&
      sample.stable > 0 && sample.stable <= sample.verified && finite(sample.supportAmountPct) &&
      sample.supportAmountPct > 50 && sample.supportAmountPct <= 100;
    if (broad) {
      details.push('已核 ' + sample.verified + ' 只成分股，' + sample.stable + ' 只企稳，合计占样本成交额 ' + number(sample.supportAmountPct) + '%。');
      deadlines.push(sample.validUntilMs);
    }
    let summary;
    if (get('大盘风险')?.status === 'fail') summary = '大盘走弱，暂停新增仓位。';
    else if (trendState === 'fail') summary = '五日趋势未通过，先等板块企稳。';
    else if (trendState !== 'pass') summary = '五日趋势待核，暂无法判断板块方向。';
    else if (repairState === 'fail') summary = '五日趋势通过，本轮反弹修复未达标，降低选股优先级。';
    else if (broad) summary = '五日趋势通过，成分股企稳已有成交支持，可优先比较同行。';
    else if (repairState === 'pass') summary = '五日趋势通过，反弹修复领先，仍需核对成分股是否普遍企稳。';
    else summary = '五日趋势通过，相对大盘的反弹力度待核。';
    if (!details.length && (trendState === 'pass' || trendState === 'fail')) details.push('五日趋势截至 ' + trends.asOf + ' 收盘。');
    return {name,summary,detail:details.join(' '),validUntilMs:deadlines.length ? Math.min(...deadlines) : undefined};
  }

  function forReport(data, ticket = {}) {
    const meta = data?.meta || {}, strategy = data?.advice?.strategy || {};
    const image = meta.screenshotReview === true ? meta.imageOrder : null;
    if (image && (ticket.code && image.code !== ticket.code || ticket.side && image.side !== ticket.side))
      return [row('委托标的与方向','unknown','请核对本次截图中的证券代码与买卖方向。')];
    const order = image || ticket, code = order.code, buy = order.side === '买入';
    if (!digits(code) || !buy && order.side !== '卖出') return [row('委托标的与方向','unknown','需确认六位证券代码和买卖方向。')];
    const rows = [timingRow(meta,strategy,buy)];
    rows.push(['市价','限价'].includes(order.type) ? row('委托类型','pass','已确认' + order.type + '委托。') :
      row('委托类型','unknown','需确认是限价还是市价委托。'));
    if (!buy) return rows.concat(sellableRow(order));
    const radarRow = buyRadarRow(meta,data?.advice,code);
    if (radarRow) rows.push(radarRow);
    rows.push(payoffRow(meta.orderPayoff,code,strategy.expired),activityRow(meta.activityScreen,code));
    const compared = meta.orderComparison?.code === code ? meta.orderComparison : null;
    rows.push(...trendRows(meta.trends,code,compared?.sectorCode));
    if (compared && strategy.expired !== true) {
      const groupPair = compared.sectorRecovery, stockPair = compared.stockRecovery;
      const trendBoard = meta.trends?.stock?.code === code ? meta.trends.sector?.code : '';
      const conflict = /^BK\d{4,6}$/.test(trendBoard) && trendBoard !== compared.sectorCode;
      const basis = !conflict && sectorRepairBasis(meta,compared,meta.trends?.asOf,Date.now());
      const sector = groupPair?.available && !basis ? row('板块修复加分项','unknown',conflict ? '本股的行业代码待核对。' : '板块与参照指数的比较时点待核。') :
        recoveryRow('板块修复加分项',groupPair,compared.sectorCode,compared.benchmarkCode);
      const matched = basis && groupPair?.available && groupPair.peakDate && groupPair.peakDate === stockPair?.peakDate &&
        groupPair.troughDate && groupPair.troughDate === stockPair?.troughDate && groupPair.asOfMs === stockPair?.referenceAsOfMs;
      const stock = stockPair?.available && !matched ? row('个股修复加分项','unknown','个股与板块缺少同一回撤和反弹窗口。')
        : recoveryRow('个股修复加分项',stockPair,code,compared.sectorCode);
      if (sector) rows.push(sector);
      if (stock) rows.push(stock);
      if (finite(compared.volumeRatio) && compared.volumeRatio >= 0) {
        const age = stamp(meta.marketAsOf) - stamp(compared.volumeAsOf);
        if ([3,4].includes(compared.referenceSessions) && age >= 0 && age < 7 * 60000)
          rows.push(row('同刻成交量',mark(compared.volumeRatio >= 1),'本股最近完整五分钟成交量为前 ' +
            compared.referenceSessions + ' 日同刻均量的 ' + number(compared.volumeRatio) + ' 倍。1 倍是反弹候选的量能门槛。',number(compared.volumeRatio) + ' 倍'));
        else rows.push(row('同刻成交量','unknown','同刻量比的交易时点或历史样本待核实。'));
      }
    }
    if (order.availableCashYuan === 0) rows.push(row('可用资金','fail','券商显示可用资金为 0 元。'));
    return rows;
  }

  window.ReportChecks = {forReport,sectorAssessment};
})();
