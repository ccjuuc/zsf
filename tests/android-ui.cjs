// Run with Node 20+ and Chrome installed, or set CHROME_BIN to a Chromium executable.
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {execFile} = require('node:child_process');
const {promisify} = require('node:util');

function browserChecks() {
  const get = id => document.getElementById(id);
  function assertThat(label, condition) {
    if (!condition) throw new Error(label);
  }
  const brand = document.querySelector('header .brand');
  assertThat('the app header renders the launcher mark and name', brand.textContent.trim() === '择时笺' &&
    document.title === '择时笺' && brand.querySelector('img').naturalWidth > 0);
  function fill(id, value) {
    get(id).value = value;
    get(id).dispatchEvent(new Event('input', {bubbles: true}));
  }
  function submit(id) { get(id).querySelector('button[type=submit]').click(); }
  function share(data) { tradeCheck.newShare(); tradeCheck.receiveFields(data); }
  function reportCheck(label, status) {
    return Array.from(get('reportChecks').querySelectorAll('.check-row')).find(row =>
      label.test(row.querySelector('.check-label').textContent) && row.dataset.status === status);
  }
  const requests = [];
  const canceled = [];
  const stockNotes = [];
  let paired = false;
  let mode = 'phone';
  let reviewModel = 'gpt-5.4-mini';
  let hasKey = false;
  let hasHistory = false;
  let historyStatus = '还没有导入文件';
  const deviceActions = [];
  let lookupId = 0;
  let screenshotPrompts = 0;
  let decisions = [];
  let performance = null;
  let scans = 0;
  let cachedScan = null;
  let poolCache = {screen:null, history:{rows:[]}, hasKey:false, reviewable:false};
  const picks = [];
  let cacheReads = 0;
  let poolCacheToken, delayPoolCache = true;
  let discardedShares = 0;
  let alertsEnabled = false;
  window.AndroidHost = {
    forgetShareForManualOrder: () => { discardedShares++; },
    requestPickPoolCache: token => {
      cacheReads++;
      poolCacheToken = token;
      if (!delayPoolCache) PickPool.cacheResult(poolCache, '', token);
    },
    refreshPickPool: id => picks.push({action:'refresh', id}),
    reviewPickPool: (date, id) => picks.push({action:'review', date, id}),
    lookupMonthlyLinkage: (code, id) => { lookupId = id; },
    marketRadarRefresh: () => { scans++; },
    marketRadarCached: () => JSON.stringify(cachedScan),
    marketAlertSettings: () => JSON.stringify({enabled:alertsEnabled, permitted:true, scheduled:alertsEnabled}),
    setMarketAlerts: enabled => { alertsEnabled = enabled; tradeCheck.marketAlertSettingsChanged(); },
    realizedOverview: () => JSON.stringify(performance),
    decisionPage: before => JSON.stringify({items: decisions.filter(row => !before || row.id < before).slice(0,1),
      more: decisions.filter(row => !before || row.id < before).length > 1}),
    markDecision: (id, state) => { decisions.find(row => row.id === id).execution = state; return true; },
    markDecisionFill: (id, execution, fillShares, fillTiming) => {
      Object.assign(decisions.find(row => row.id === id), {execution, fillShares, fillTiming}); return true;
    },
    isPaired: () => paired,
    mobileSettings: () => JSON.stringify({mode, paired, hasKey, hasHistory, historyStatus, reviewModel}),
    setReviewModel: value => { reviewModel = value; return true; },
    setReviewMode: value => { mode = value; return true; },
    configureKey: () => deviceActions.push('key dialog'),
    pickHistory: () => deviceActions.push('file picker'),
    forgetKey: () => deviceActions.push('remove key dialog'),
    clearHistory: () => deviceActions.push('clear history dialog'),
    pickImage: () => deviceActions.push('image picker'),
    showImage: () => deviceActions.push('image preview'),
    reviewScreenshot: (...args) => {
      const saved = JSON.parse(localStorage.getItem('trade-check.personal-rules.v1') || '{}');
      assertThat('image request passes only saved limits', args.length === 4 &&
        args[0] === (saved.amount ? String(Number(saved.amount)) : '') &&
        args[1] === (saved.position ? String(Number(saved.position)) : '') &&
        args[2] === (saved.lossBudget ? String(Number(saved.lossBudget)) : '') &&
        args[3] === '');
      screenshotPrompts++;
    },
    cancelScreenshotReview: () => deviceActions.push('cancel screenshot'),
    savePairing: code => { paired = code === 'valid-test-code'; return paired; },
    analyze: (json, id) => requests.push({mode, payload: JSON.parse(json), id}),
    cancelAnalysis: id => canceled.push(id),
    openStockNote: code => stockNotes.push(code),
    openMarketSource: url => deviceActions.push(url),
    closeReview: () => {}
  };
  const ledgerState = {connected:false, accounts:[], message:'', busy:false, today:'2026-11-30',
    selectionMode:'default-ordinary', selectedKey:''};
  const ledgerCalls = [];
  Object.assign(window.AndroidHost, {
    tzzbState: () => JSON.stringify(ledgerState),
    connectTzzb: () => ledgerCalls.push('connect'),
    syncTzzb: (key, from) => ledgerCalls.push(key + '/' + from),
    setTzzbAuto: enabled => { ledgerState.auto = enabled; },
    cancelTzzb: () => ledgerCalls.push('cancel')
  });
  tradeCheck.tzzbChanged();
  assertThat('reading ledger settings is offline', !get('tzzbConnect').hidden && ledgerCalls.length === 0);
  get('tzzbConnect').click();
  ledgerState.connected = true;
  tradeCheck.tzzbChanged();
  get('tzzbSync').click();
  assertThat('an unloaded list resolves to the ordinary stock account', ledgerCalls.at(-1) === 'default-ordinary/' &&
    get('tzzbSync').textContent === '同步普通股票账户');
  ledgerState.accounts = [{key:'manual', label:'<script> · 手工账户'}, {key:'cash', label:'普通股票账户甲'},
    {key:'cash2', label:'普通股票账户乙'}];
  ledgerState.activeKey = 'manual';
  ledgerState.archive = '分析使用 旧副本 · 手工账户';
  ledgerState.auto = true;
  tradeCheck.tzzbChanged();
  assertThat('ambiguous ordinary selection does not reuse the active manual archive', get('tzzbSync').disabled &&
    !get('tzzbAccount').value && !get('tzzbAccount').querySelector('script') &&
    get('tzzbStatus').textContent.includes('分析使用 旧副本') && get('tzzbAuto').checked);
  get('tzzbAuto').click();
  tradeCheck.tzzbChanged();
  assertThat('disabled auto-sync reads back from the native setting', !ledgerState.auto && !get('tzzbAuto').checked);
  get('tzzbAuto').click();
  tradeCheck.tzzbChanged();
  assertThat('auto-sync can be enabled again', ledgerState.auto && get('tzzbAuto').checked);
  get('tzzbAccount').value = 'manual';
  get('tzzbAccount').dispatchEvent(new Event('change'));
  get('tzzbSync').click();
  ledgerState.busy = true;
  ledgerState.cancellable = true;
  tradeCheck.tzzbChanged();
  assertThat('busy sync blocks overlapping file operations', get('tzzbSync').disabled && get('importHistory').disabled && !get('tzzbCancel').hidden);
  get('tzzbCancel').click();
  assertThat('ledger flow uses only its native bridge', ledgerCalls.join('|') === 'connect|default-ordinary/|manual/|cancel' && requests.length === 0);
  Object.assign(ledgerState, {busy:false, cancellable:false, connected:false, accounts:[], activeKey:'', archive:''});
  tradeCheck.tzzbChanged();
  Object.assign(ledgerState, {connected:true, selectedKey:'cash',
    accounts:[{key:'manual',label:'手工副本'},{key:'cash',label:'股票账户 · 普通股票账户'}]});
  tradeCheck.tzzbChanged();
  assertThat('ordinary account is selected by default', get('tzzbAccount').value === 'cash');
  get('tzzbSync').click();
  assertThat('default sync resolves the ordinary account again', ledgerCalls.at(-1) === 'default-ordinary/');
  Object.assign(ledgerState, {selectedKey:'manual',selectionMode:'manual'});
  tradeCheck.tzzbChanged();
  assertThat('an explicitly saved manual account reappears', get('tzzbAccount').value === 'manual');
  get('tzzbSync').click();
  assertThat('saved choice uses the same archive after reopening', ledgerCalls.at(-1) === 'manual/');
  get('tzzbAccount').value = 'cash';
  get('tzzbAccount').dispatchEvent(new Event('change'));
  get('tzzbSync').click();
  assertThat('explicit ordinary selection targets its specific archive', ledgerCalls.at(-1) === 'cash/');
  let accountState = {active:true, connected:true, busy:false, label:'测试账本', syncedTo:'2026-11-30'};
  window.AndroidHost.ledgerReviewState = () => JSON.stringify(accountState);
  window.AndroidHost.reviewLedger = () => ledgerCalls.push('review');
  window.AccountReview.render();
  get('updateAccountReview').click();
  assertThat('ledger review requests only an account analysis', ledgerCalls.at(-1) === 'review' && requests.length === 0);
  accountState.report = {from:'2026-01-01',to:'2026-11-30',profit:10,returnPct:1,updatedAt:1,
    transfers:{items:[{code:'600000',name:'独立入账',profit:60}],without:-50},
    years:[],habits:{state:'ready',year:'2026',recent:{rounds:2,wins:1,losses:1,meanWin:10,meanLoss:-60,
    downAddRounds:1,downAddGross:-60,otherRounds:1,otherGross:10}}};
  window.AccountReview.render();
  assertThat('isolates special gains and compares trading rounds', get('accountReviewBody').textContent.includes('-50.00') &&
    get('accountReviewBody').textContent.includes('首次卖出前') && !get('accountReview').hidden);
  accountState = {active:false};
  window.AccountReview.render();
  assertThat('another source hides old private report', get('accountReview').hidden && get('accountReviewBody').textContent === '');
  Object.assign(ledgerState, {connected:false, accounts:[], selectedKey:'', selectionMode:'default-ordinary'});
  tradeCheck.tzzbChanged();
  const mockResult = {
    advice: {summary: '测试分析', history: '测试历史', market: '测试行情', actions: ['核对数量'], limitations: ['样本有限']},
    meta: {model: 'test-model', generatedAt: '2026-10-01T08:02:00Z', marketSource: '测试源',
      marketAsOf: '2026-09-30T07:00:00Z', marketFreshness: '上一交易日收盘', historyCount: 3,
      historyStart: '2026-09-01', historyEnd: '2026-09-30', historySource:'股票笔记手工记录', notesStatus: '匹配到 1 条计划'}
  };
  const buy = {code: '600000', side: '买入', price: '12.30', quantity: '100'};
  const originalNow = Date.now;
  const scanTime = Date.parse('2026-11-30T10:30:00+08:00');
  Date.now = () => scanTime;
  const payoff = {available:true,qualified:true,entry:10,stop:9.5,target:11.25,ratio:2.5,asOf:'2026-11-27'};
  const confirmed = scanTime - 60000, expiry = scanTime + 120000;
  const leader = {sectorCode:'BK0001',leaderQualified:true,validUntilMs:expiry,
    recovery:{available:false,reason:'复权资料不足',summary:'同轮修复待核'},liquiditySummary:'换手率 2.30%',
    leaderEvidence:{sampleSize:12,received:15,dayRank:1,fiveDayRank:2,amountRank:2,validUntilMs:expiry,turnoverState:'observed'}};
  const participation = {sectorCode:'BK0001',universe:12,target:12,verified:12,verifiedQuartiles:[3,3,3,3],sampled:false,
    confirmationAsOfMs:confirmed-60000,asOfMs:scanTime,validUntilMs:scanTime+180000};
  for (const prefix of ['', 'early']) {
    for (const [key,value] of Object.entries({stable:8,stableAmountYuan:700,totalAmountYuan:1000,largestAmountYuan:200,
      largestStable:true,exLargestStable:7,supportAmountPct:70,exLargestAmountPct:62.5})) {
      participation[prefix ? prefix+key[0].toUpperCase()+key.slice(1) : key] = value;
    }
  }
  const industry = {code:'BK0001',name:'行业甲',earlyStabilized:true,stabilizedAtMs:confirmed - 120000,
    marketConfirmedAtMs:confirmed,validUntilMs:expiry,stabilizationFrame:'intraday',formationFrame:'fromHigh',
    formationFrom:'2026-11-17',priorThrough:'2026-11-27',formationSectorPct:-8,formationBenchmarkPct:0.7,reason:'板块强于基准',participation,
    recovery:{available:false,reason:'无共同回撤',summary:'未形成可比区间'}};
  const scan = {state:'rebound', live:true,alertable:true, reboundRuleVersion:4,marketConfirmedAtMs:confirmed,
    market:'双指数企稳 · 上证 +0.85%、深成 +1.15% · 上涨 3600 家、下跌 1200 家、平盘 200 家', asOf:new Date(scanTime).toISOString(), validUntilMs:expiry, sectors:[industry],
    stocks:[{...leader,name:'候选甲', code:'600001', sector:'行业甲', reason:'个股量价确认', amplitudePct:3.25, amountYuan:75100000, payoff,
      activityScreen:{state:'pass',summary:'两个月内有一天上涨超过 5%'},
      volumeBarEnd:'2026-11-30T10:25:00+08:00', asOf:new Date(scanTime).toISOString(), volumeSource:'同期分时'},
      {...leader,name:'空间未确认',code:'600003',sector:'行业甲',activityScreen:{state:'pass'}},
      {...leader,name:'活跃度未达标',code:'600004',sector:'行业甲',payoff,activityScreen:{state:'block'}},
      {name:'错配乙', code:'600002', sector:'行业乙'}]};
  assertThat('stock tools make no calls on the order page', cacheReads === 0 && !picks.length);
  get('tabRadar').click();
  get('radarRefresh').click();
  assertThat('radar starts without screenshot or API key and coalesces taps', scans === 1 && !get('radarPage').hidden);
  assertThat('the market page opens before the local cache answers and still accepts refresh', cacheReads === 1 && !picks.length &&
    get('poolStatus').textContent.includes('正在读取') && !get('poolRefresh').disabled && get('poolReview').hidden);
  const pick = {rank:1,code:'600001',name:'候选甲',sectorCode:'BK0001',sectorName:'行业甲',track:'前期回落后修复',reason:'修复强于行业',
    dayPct:3.1,turnoverPct:2.08,amountYi:1.2,pe:21.3};
  const alternate = {...pick,rank:2,code:'600003',name:'候选丙',rps5:91};
  const paper = {rows:[{date:'2026-11-26',rulePick:pick, aiPick:{code:'WAIT'},
    h1:{rule:{state:'ok',pct:2,excessPct:1},ai:{state:'ok',pct:0,excessPct:-1}},
    h5:{rule:{state:'pending',label:'待到期'},ai:{state:'missing',label:'行业缺行情'}}}],
    stats:{1:{pairedN:1,rule:{n:1,observedN:1,meanPct:2,meanExcessPct:1,beatPct:100,lossN:0},
      ai:{n:1,observedN:1,meanPct:0,meanExcessPct:-1,beatPct:0,lossN:0}},5:{pairedN:0,rule:{n:0,observedN:1},ai:{n:0,observedN:0}}}};
  const poolScreen = {date:'2026-11-27',asOf:'2026-11-27T15:00:00+08:00',coverage:'完成收盘筛选',candidates:[pick,alternate],
    discovery:{scope:'测试有效沪深样本',profiles:[{id:'rs',label:'相对强势',description:'强于行业',matched:8,rows:[pick]},
      {id:'value',label:'估值观察',matched:0,rows:[]}],sectors:[{sectorCode:'BK0001',sectorName:'行业甲',dayPct:1,breadthPct:75,quoteCount:8,count:6,rows:[alternate]}]}};
  pick.signalAge = 'second';
  paper.signalStudy = {1:{'second/under5':{n:2,days:1,excess:0.8,adverse:-1.5}},3:{'second/under5':{n:0,days:0,pending:2}}};
  poolScreen.discovery.date = poolScreen.date;
  poolScreen.discovery.sectors[0].breakouts = {date:poolScreen.date,method:'panel',eligible:6,asked:6,verified:5,crossed:3,held:2};
  get('poolRefresh').click(); get('poolRefresh').click();
  assertThat('refresh coalesces taps', picks.length === 1 && picks[0].action === 'refresh');
  tradeCheck.pickPoolResult({}, '过期响应', picks[0].id + 30);
  assertThat('out of order callback cannot release inflight request', get('poolRefresh').disabled && !get('poolStatus').textContent.includes('过期'));
  poolCache = {screen:poolScreen,history:paper,hasKey:true,reviewable:true};
  tradeCheck.pickPoolResult(poolCache, null, picks[0].id);
  PickPool.cacheResult({screen:null, history:{rows:[]}}, '', poolCacheToken);
  delayPoolCache = false;
  assertThat('rules and model remain separate until manual review', !get('poolReview').disabled && !get('poolReview').hidden &&
    get('poolSummary').textContent.includes('规则观察首位') && !get('poolSummary').textContent.includes('GPT 观察结果'));
  get('poolReview').click(); get('poolReview').click(); get('poolRefresh').click();
  assertThat('manual model request fixed to frozen date and never duplicated', picks.length === 2 && picks[1].date === poolScreen.date);
  tradeCheck.pickPoolResult(null, '无法连接，请检查手机代理', picks[1].id);
  assertThat('model failure appears inline and permits retry', get('poolStatus').textContent.includes('代理') && !get('poolReview').disabled);
  get('poolReview').click();
  tradeCheck.pickPoolResult(null, '早先的失败', picks[1].id);
  assertThat('late error cannot interrupt retry', get('poolReview').disabled);
  poolCache = {...poolCache,screen:{...poolScreen,aiPick:{code:'WAIT',reason:'候选分歧'}},reviewable:false};
  tradeCheck.pickPoolResult(poolCache, null, picks[2].id);
  assertThat('voluntary cash decision saved distinctly from missing review', get('poolSummary').textContent.includes('持币观察') && get('poolReview').hidden);
  assertThat('a closed paper journal does not render hidden rows', !get('poolPaperBook').childElementCount);
  const paperDetails = get('poolPaper');
  paperDetails.open = true; paperDetails.dispatchEvent(new Event('toggle'));
  const dailyPicks = get('poolPaperBook').querySelector('details');
  assertThat('daily paper results wait for their own disclosure', !dailyPicks.querySelector('.pool-entry'));
  dailyPicks.open = true; dailyPicks.dispatchEvent(new Event('toggle'));
  const paperText = get('poolPaperBook').textContent;
  assertThat('frozen signal cohorts reach the real history panel',paperText.includes('连续第 2 日') && paperText.includes('+0.80 个点'));
  const horizonSelect = get('poolPaperBook').querySelector('select');
  horizonSelect.value = '3'; horizonSelect.dispatchEvent(new Event('change'));
  assertThat('unmatured cohort never invents zero returns',get('poolPaperBook').textContent.includes('2 待到期')
    && !get('poolPaperBook').textContent.includes('+0.80 个点'));
  assertThat('paper returns distinguish actual cash from unavailable horizons', paperText.includes('+2.00%') && paperText.includes('0.00%') &&
    paperText.includes('待配对') && paperText.includes('行业缺行情') && !paperText.includes('NaN'));
  fill('monthlyCode', '123');
  submit('monthlySearch');
  assertThat('local lookup requires a full symbol', get('monthlyResult').textContent.includes('6 位'));
  fill('monthlyCode', '600001');
  submit('monthlySearch');
  const pendingLookup = lookupId;
  submit('monthlySearch');
  assertThat('repeated lookup taps coalesce with a visible loading state', lookupId === pendingLookup &&
    get('monthlySearch').querySelector('button').disabled && get('monthlyResult').textContent.includes('正在'));
  tradeCheck.monthlyLookupResult(lookupId, {coverage:'本期覆盖行业',stock:{state:'ready',stockCode:'600001',
    month:'2026-11',start:'2026-08-03',asOf:'2026-10-30',market:'沪深300',stockName:'样本甲',sectorName:'行业甲',
    sectors:[{id:'BK0002',name:'行业乙',r:-.52,n:59}],peers:[{id:'600002',name:'同行乙',r:.63,n:60},
      {id:'600003',name:'同行丙',r:-.48,n:60}]}});
  assertThat('dated local lookup renders both signs without an order or model call',
    get('monthlyResult').textContent.includes('反向') && get('monthlyResult').textContent.includes('-0.52') &&
    get('monthlyResult').textContent.includes('同行乙') && get('monthlyCoverage').textContent.includes('本期') &&
    get('monthlyResult').textContent.includes('仅供回看，交易判断不采用'));
  fill('monthlyCode', '600002');
  tradeCheck.monthlyLookupResult(lookupId, {coverage:'旧的查询结果'});
  assertThat('editing the symbol invalidates previous results', !get('monthlyResult').textContent &&
    !get('monthlyCoverage').textContent.includes('旧的'));
  submit('monthlySearch');
  tradeCheck.monthlyLookupResult(lookupId, {});
  assertThat('lookup without stock data shows a retryable result', !get('monthlySearch').querySelector('button').disabled &&
    get('monthlyResult').textContent.includes('请重试'));
  get('marketAlerts').click();
  assertThat('native scheduling opt-in is displayed', alertsEnabled && get('radarAlertStatus').textContent.includes('15 分钟'));
  tradeCheck.marketRadarResult(scan, null);
  assertThat('Friday observation matches Monday verified name and sector', get('poolLive').textContent.includes('盘中已通过核验 · 候选甲') &&
    !get('poolLive').textContent.includes('候选丙'));
  const realTimer = window.setTimeout;
  let onQuoteExpiry;
  window.setTimeout = (callback, ms, ...args) => {
    if (ms === 5001) onQuoteExpiry = callback;
    return realTimer(callback, ms, ...args);
  };
  tradeCheck.marketRadarResult({...scan,stocks:[{...scan.stocks[0],validUntilMs:scanTime+5000}]}, null);
  window.setTimeout = realTimer;
  Date.now = () => scanTime + 5002;
  onQuoteExpiry();
  assertThat('shorter stock-level expiry clears the match without waiting for the next scan', !get('poolLive').textContent.includes('盘中已通过'));
  Date.now = () => scanTime;
  tradeCheck.marketRadarResult(scan, null);
  const radar = get('radarSnapshot');
  assertThat('fresh rebound displays only actual industry members and sentiment gauge', radar.textContent.includes('候选甲 600001') &&
    !radar.textContent.includes('错配乙') && radar.textContent.includes('板块强于基准') &&
    Boolean(radar.querySelector('.radar-stock-card')) && get('headerContext').textContent === '盘中大盘' &&
    radar.textContent.includes('情绪温度') && radar.textContent.includes('回暖活跃'));
  const breakdown = radar.querySelector('li details');
  assertThat('qualified stocks show risk and potential upside before details', radar.textContent.includes('收益风险比 2.50 倍') &&
    radar.textContent.includes('+12.50%') && radar.textContent.includes('−5.00%') && !radar.textContent.includes('空间未确认') &&
    !radar.textContent.includes('活跃度未达标') && breakdown.textContent.includes('历史涨幅门槛 · 已通过'));
  assertThat('selection rules and payoff formula can be reviewed without a GPT call', get('selectionRules').textContent.includes('(T − E) ÷ (E − S)') &&
    get('selectionRules').textContent.includes('忽略交易费用'));
  assertThat('candidate volatility and bar time are optional details', !breakdown.open && breakdown.textContent.includes('振幅 3.25%') &&
    breakdown.textContent.includes('0.75 亿元') && breakdown.textContent.includes('10:25:00') && breakdown.textContent.includes('同期分时'));
  for (const other of [
    {...scan, reboundRuleVersion:1},
    {...scan, reboundRuleVersion:2},
    {...scan, reboundRuleVersion:3},
    {...scan, sectors:[{...industry,participation:null}]},
    {...scan, sectors:[{...industry,participation:{...participation,earlyStable:3}}]},
    {...scan, sectors:[{...industry,stabilizedAtMs:confirmed}]},
    {...scan, sectors:[{...industry,formationSectorPct:-3}]},
    {...scan, stocks:[{...scan.stocks[0],sectorCode:'BK0002'}]},
    {...scan, stocks:[{...scan.stocks[0],leaderEvidence:{...leader.leaderEvidence,fiveDayRank:8}}]},
    {...scan, stocks:[{...scan.stocks[0],validUntilMs:scanTime}]}
  ]) {
    tradeCheck.marketRadarResult(other, null);
    assertThat('invalid full rule evidence removes paper pool match', !get('poolLive').textContent.includes('盘中已通过'));
    assertThat('only a timely, verified leader from an earlier-stabilizing sector is displayed', !radar.textContent.includes('候选甲'));
  }
  tradeCheck.marketRadarResult({...scan, state:'risk'}, null);
  assertThat('broad risk advises reducing risk and removes buys', radar.textContent.includes('复核减仓') && !radar.textContent.includes('候选甲'));
  tradeCheck.marketRadarResult({...scan, state:'watch', alertable:false}, null);
  assertThat('watch removes candidates', !radar.textContent.includes('候选甲'));
  tradeCheck.marketRadarResult({...scan, validUntilMs:scanTime - 1}, null);
  assertThat('expired member quote removes candidates', radar.textContent.includes('已失效') && !radar.textContent.includes('候选甲'));
  tradeCheck.marketRadarResult(null, '行情获取失败');
  assertThat('failed refresh drops old candidates', radar.hidden && get('radarStatus').textContent === '行情获取失败');
  cachedScan = scan;
  tradeCheck.marketRadarResult(null, '行情获取失败');
  assertThat('disk cache is dated historical context with no recommendations', !radar.hidden &&
    radar.textContent.includes('仅供回看') && !radar.textContent.includes('候选甲'));
  get('tabOrder').click(); tradeCheck.openMarketRadar();
  assertThat('system notification opens same page without a paid call', !get('radarPage').hidden && scans === 2 && !requests.length && !screenshotPrompts);
  tradeCheck.marketRadarResult({...scan, state:'unavailable', alertable:false}, null);
  get('tabOrder').click();
  get('tabPicks').click();
  assertThat('first-level discovery opens straight to screeners with no GPT call', get('radarTitle').textContent === '选股中心' &&
    !get('discoveryCard').hidden && !picks.slice(3).length && !get('discoveryFilters').hidden);
  assertThat('old research cannot default to momentum leaders', get('discoveryFilter').value === 'entry' &&
    get('discoveryCount').textContent.includes('尚无入场核验') && !get('discoveryTable').textContent);
  const audited = {date:poolScreen.date, sample:2, pending:0, matched:1, rows:[alternate],
    byCode:{[pick.code]:{state:'watch',note:'收盘已到20日高点'},[alternate.code]:{
      state:'pass',note:'收盘达标 · VCP口袋支点',ratio:2.5,stop:8,target:15,riskPct:20,aiScore:86,bias5Pct:2.1,profitChipPct:86.6}}};
  PickDiscovery.render({...poolScreen,discovery:{...poolScreen.discovery,entryScreen:audited}},false,'');
  assertThat('only verified close cases enter default list and downside, RPS and profit chips are visible', get('discoveryTable').textContent.includes('候选丙') &&
    !get('discoveryTable').textContent.includes('候选甲') && get('discoveryTable').textContent.includes('−20.00%') &&
    Boolean(get('discoveryTable').querySelector('.pick-card')) && get('discoveryTable').textContent.includes('量化 86 分') &&
    get('discoveryTable').textContent.includes('RPS 91') && get('discoveryTable').textContent.includes('获利盘 87%') &&
    get('tabPicks').getAttribute('aria-current') === 'page' && get('radarAlertCard').hidden);
  PickDiscovery.render({...poolScreen,discovery:{...poolScreen.discovery,entryScreen:{...audited,date:'2026-11-26'}}},false,'');
  assertThat('inconsistent snapshot dates cannot attach an entry pass', !get('discoveryTable').textContent);
  const distanceRows = [5, undefined, -0.01, 4.9999, 0].map((bias, i) =>
    ({...alternate, code:'60000' + (i + 1), name:'距离样本' + i, bias20Pct:bias}));
  const distanceScreen = {...audited, rows:distanceRows, byCode:{}, matched:5, sample:5, displayLimit:3};
  const distances = screen => PickDiscovery.render({...poolScreen,discovery:{...poolScreen.discovery,entryScreen:screen}},false,'');
  distances(distanceScreen);
  get('bias20Near').click();
  const cards = () => [...get('discoveryTable').querySelectorAll('.pick-card-title b')].map(n => n.textContent).join('/');
  assertThat('MA20 range filters the full verified list and retains ranking and exact zero', cards() === '距离样本3/距离样本4' &&
    get('bias20Status').textContent.includes('2 只符合') && get('bias20Status').textContent.includes('1 只均线待核'));
  distances({...distanceScreen, rows:distanceRows.slice(0, 3)});
  assertThat('empty range does not return unknown, below-average or exactly-five-percent rows',
    !cards() && get('bias20Status').textContent.includes('0 只符合'));
  get('bias20All').click();
  assertThat('show all restores the list with an unknown marker', cards() === '距离样本0/距离样本1/距离样本2' &&
    get('discoveryTable').textContent.includes('距20日线待核'));
  PickDiscovery.render(poolScreen,false,'');
  get('discoveryFilter').value = 'rs'; get('discoveryFilter').dispatchEvent(new Event('change'));
  assertThat('strategy table shows matched versus displayed plus financial data and missing fields', get('discoveryCount').textContent.includes('命中 8 只 · 展示 1 只') &&
    get('discoveryTable').textContent.includes('入场条件待核') &&
    get('discoveryTable').textContent.includes('21.30') && get('discoveryTable').textContent.includes('—') && get('discoveryTable').textContent.includes('修复强于行业'));
  const saveButton = get('discoveryTable').querySelector('button');
  saveButton.click();
  assertThat('saving a candidate preserves the tapped button and updates its label', get('discoveryTable').querySelector('button') === saveButton &&
    saveButton.textContent === '移除自选' && !get('savedPicks').childElementCount);
  const savedDetails = get('savedPicksTitle').parentElement;
  savedDetails.open = true; savedDetails.dispatchEvent(new Event('toggle'));
  assertThat('watchlist persists only identity and locality', get('savedPicks').textContent.includes('候选甲') &&
    !localStorage.getItem('trade-check.discovery-watchlist.v1').includes('dayPct'));
  get('bySector').click();
  assertThat('sector lookup uses its own membership and prices', get('discoveryTable').textContent.includes('候选丙') &&
    !get('discoveryTable').textContent.includes('候选甲') && get('discoveryBasis').textContent.includes('75.00%') &&
    get('discoveryBasis').textContent.includes('8 只有效报价') && get('discoveryCount').textContent.includes('可选 6 只'));
  assertThat('sector breakout retention shows its denominator and verified coverage',
    get('discoveryBasis').textContent.includes('盘中突破 3 只，收盘守住 2 只，守住率 67%')
    && get('discoveryBasis').textContent.includes('5/6 只日线已核'));
  get('byProfile').click(); get('discoveryFilter').value = 'value'; get('discoveryFilter').dispatchEvent(new Event('change'));
  assertThat('empty strategy gives a clear local result', get('discoveryCount').textContent.includes('本组暂无候选') && !get('discoveryTable').textContent);
  tradeCheck.newShare(true);
  fill('code','600005'); fill('price','20'); fill('quantity','1000');
  document.querySelector('input[name="side"][value="卖出"]').click();
  get('tabPicks').click();
  get('savedPicks').querySelector('.check-picked').click();
  tradeCheck.receiveFields({code:'600005',side:'卖出',price:'22',quantity:'300'});
  assertThat('watchlist starts a fresh manual ticket and discards stale image, side, quantity and quote', discardedShares === 1 &&
    !get('orderPage').hidden && get('manualOrder').open && get('showImage').hidden && get('reviewScreenshot').hidden &&
    get('code').value === pick.code && get('manualStockName').textContent === pick.name &&
    !get('price').value && !get('quantity').value && !document.querySelector('input[name="side"]:checked') && !requests.length && !screenshotPrompts);
  fill('code', '600006');
  assertThat('editing the symbol clears the previous name', get('manualStockName').hidden && !get('manualStockName').textContent);
  get('tabPicks').click();
  get('bySector').click(); get('discoveryTable').querySelector('.check-picked').click();
  assertThat('research candidate also prefills identity only', discardedShares === 2 && get('code').value === alternate.code &&
    get('manualStockName').textContent === alternate.name && !get('price').value && !requests.length);
  get('tabPicks').click();
  get('savedPicks').querySelector('button').click();
  assertThat('watchlist removal persists', localStorage.getItem('trade-check.discovery-watchlist.v1') === null);
  poolCache = {...poolCache,screen:{...poolScreen,date:'2026-11-26',asOf:'2026-11-26T15:00:00+08:00'}};
  const scansBeforeSwitch = scans;
  get('tabRadar').click();
  get('tabRadar').click();
  assertThat('switching or re-tapping market tabs keeps the in-flight radar request', scans === scansBeforeSwitch);
  tradeCheck.marketRadarResult(scan, null);
  assertThat('older pool cannot gain a current live pass even on exact code match', get('discoveryCard').hidden && !get('poolLive').textContent.includes('盘中已通过'));
  poolCache = {...poolCache,reviewable:true,screen:{...poolScreen,referenceOnly:true,poolPending:true}};
  get('tabPicks').click();
  tradeCheck.marketRadarResult(scan, null);
  assertThat('bundled research exposes dated reference only and never a frozen or actionable pool', get('discoveryStatus').textContent.includes('随版本附带的收盘研究') &&
    get('discoveryStatus').textContent.includes('2026-11-27') && get('poolSummary').textContent.includes('本机尚无当日冻结名单') &&
    !get('poolSummary').textContent.includes('活跃度待核') && get('poolLive').hidden && get('poolReview').hidden);
  get('tabOrder').click();
  Date.now = originalNow;
  const screenshotAction = get('reviewScreenshot');
  const status = get('screenshotReviewStatus');
  const screenshotReport = {
    advice: {...mockResult.advice, sizing: '暂缓新增仓位', sector: '测试板块适宜性', backdrop: '测试近期事件对本笔的影响',
      marketOutlook: '测试大盘短线情景推演', priceLevels: '测试关键买卖参考区间', nextDayPlan: '测试下一交易日操作预案'},
    meta: {...mockResult.meta, screenshotReview: true, imageOrder: {code: buy.code, side: '买入', price: '', quantity: ''},
      historyCount: 0, historySource: '未导入', historyStart: '', historyEnd: '', sectorSummary: '测试行业 · 3 家同业 · 测试数据源',
      linkageSummary: '个股比本板块高 1.2 个百分点。近 20 日与测试板块相关系数 0.61。',
      monthlyLinkage: {state:'ready', month:'2026-09', start:'2026-06-04', asOf:'2026-08-31',
        market:'沪深300', stockCode:buy.code, stockName:'目标股',sectorName:'甲行业', own:{r:.22,n:59,stable:false},
        sectors:[{name:'乙行业',id:'BK0002',r:-.53,n:60,marketDownN:29,bothDownN:12}], peers:[{name:'同向同行',id:'600002',r:.62,n:56,marketDownN:10}],
        checkedSectorQuotes:true, observation:'同向同行上涨，目标股未跟涨。'},
      orderVsQuote: {description: '委托价高于快照价。', asOf: '2026-09-30T10:00:00+08:00'},
      trends: {reboundWindow:{summary:'沪深300修复前20日与匹配日后累计对照，盘中尚待收盘。'},
        stock: {available: true, name: '样本股', asOf: '2026-09-29', close: 10, ma5: 9.8, direction: '向上', position: '上方',
        volume: {available: true, ratio: 1.2}}},
      intradayVolume: {stock: {available: true, asOf: '2026-09-30 10:00', summary: '最近 5 分钟相对量 0.75 倍。'}},
      backdropSummary: '测试外围与当期公告',
      backdrop: {coverage: '测试覆盖', indices: [{name: '测试指数', asOf: '2026-09-30', close: 100, changePct: -1.15}],
        events: [
          {source: '美联储', title: '测试可核实来源', publishedAt: '2026-09-30T08:02:00Z',
            url: 'https://www.federalreserve.gov/newsevents/pressreleases/monetary20260930a.htm'},
          {source: '未知', title: '<script>测试不可信标题</script>', publishedAt: '2026-09-30T08:02:00Z', url: 'https://unverified.example/item'}
        ]},
      peerHistory: {available: true, from: '2026-08-03', to: '2026-09-30', sessions: 42, steadierCodes: ['600002'], rows: [
        {code: '600002', name: '测试同业', annualizedVolatilityPct: 13.02, maxDrawdownPct: 4.1, returnPct: -1.8},
        {code: buy.code, name: '测试目标', annualizedVolatilityPct: 21.2, maxDrawdownPct: -7.93, returnPct: 2.75}
      ]}}
  };
  tradeCheck.newShare(false);
  assertThat('missing image cannot request screenshot advice', screenshotAction.hidden);
  tradeCheck.newShare(true);
  assertThat('received image immediately offers direct advice without the form or a history setup gate',
    !screenshotAction.hidden && screenshotAction.textContent === '直接用截图分析' && !get('manualOrder').open && get('setupNeeded').hidden);
  screenshotAction.click();
  assertThat('missing handset key stays inline without a popup', !status.hidden && status.textContent.includes('API Key') &&
    !deviceActions.includes('key dialog') && screenshotPrompts === 0 && !get('imageUploadNote').hidden);
  hasKey = true;
  mode = 'computer';
  tradeCheck.settingsChanged();
  screenshotAction.click();
  assertThat('computer mode can use phone key without pairing or history', screenshotPrompts === 1 && status.hidden);
  screenshotAction.click(); // A second tap before the native start callback must not send again.
  tradeCheck.screenshotReviewStarted();
  screenshotAction.click();
  assertThat('one in-flight screenshot analysis for rapid taps', screenshotPrompts === 1 && screenshotAction.disabled &&
    !status.hidden && get('orderError').hidden);
  tradeCheck.screenshotReviewFinished(screenshotReport, null);
  assertThat('blank form goes straight to advice, including buy assessment and financial data provenance',
    !get('resultPage').hidden && !get('gptReport').hidden && get('reportTitle').textContent === '买入判断' &&
    get('analysisSummary').textContent === mockResult.advice.summary && get('analysisMeta').textContent.includes('0 笔') &&
    get('analysisMeta').textContent.includes('未导入') && get('analysisMeta').textContent.includes('测试行业') &&
    get('analysisMeta').textContent.includes('板块联动 · 个股比本板块高 1.2 个百分点') &&
    get('analysisMeta').textContent.includes('相关系数 0.61') && get('analysisMeta').textContent.includes('因果关系') &&
    get('analysisSections').textContent.includes('个股与大盘行情') && get('analysisSections').textContent.includes('板块适宜性、联动与同业备选') &&
    get('analysisSections').textContent.includes('暂缓新增仓位') && get('analysisSections').textContent.includes('相对量 0.75 倍') &&
    get('analysisSections').textContent.includes('均线 9.8') && get('analysisSections').textContent.includes('高于快照价') &&
    get('analysisSections').textContent.includes('测试近期事件对本笔的影响') && get('analysisSections').textContent.includes('买入前可做的事') &&
    get('analysisSections').textContent.includes('大盘走势推演') && get('analysisSections').textContent.includes('测试大盘短线情景推演') &&
    get('analysisSections').textContent.includes('关键买卖参考点') && get('analysisSections').textContent.includes('测试关键买卖参考区间') &&
    get('analysisSections').textContent.includes('下一交易日预案') && get('analysisSections').textContent.includes('测试下一交易日操作预案') &&
    get('screenshotOrder').textContent.includes(buy.code) && get('orderSummary').hidden && get('localDetails').hidden &&
    requests.length === 0 && get('code').value === '' && !get('manualOrder').open);
  const comparison = get('reportEvidence').querySelector('.peer-history:not(.trend-overview)');
  const evidence = get('reportEvidence');
  assertThat('monthly comparison separates signed historical relations and same-day movements without a popup',
    evidence.textContent.includes('剔除本股') && evidence.textContent.includes('未达到样本门槛') &&
    evidence.textContent.includes('沪深300下跌的 29 天中，双方同跌 12 天') && evidence.textContent.includes('下跌样本仅 10 天') &&
    evidence.textContent.includes('反向　乙行业　-0.53，60 日') && evidence.textContent.includes('正向　同向同行 600002　+0.62，56 日') &&
    evidence.textContent.includes('本次未取得可对齐的行业指数报价') &&
    get('analysisSections').textContent.split('同向同行上涨，目标股未跟涨。').length === 2);
  assertThat('repair observation displays once with its provisional basis',
    get('analysisSections').textContent.includes('回落与修复期对照') &&
    get('analysisSections').textContent.split(screenshotReport.meta.trends.reboundWindow.summary).length === 2);
  const previousBuy = document.createElement('div');
  tradeCheck.renderMonthlyLinkage(previousBuy,{...screenshotReport.meta.monthlyLinkage,
    recentLinkedBuy:{id:'600002',name:'同行甲',date:'2026-09-29',r:.68,n:58,marketDownN:22,bothDownN:11}});
  assertThat('broker buy evidence prompts only conditional exposure checks', previousBuy.textContent.includes('券商明细显示 2026-09-29 买入过同行甲') &&
    previousBuy.textContent.includes('若仍持有') && previousBuy.textContent.includes('双方同跌 11 天'));
  assertThat('decision appears above the detailed market scenarios and data sources', !evidence.open &&
    (get('reportChecks').compareDocumentPosition(evidence) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0);
  assertThat('old reports retain detailed market reasoning when expanded', evidence.querySelector('.trend-overview').tBodies[0].rows.length === 3 &&
    evidence.textContent.includes(screenshotReport.advice.priceLevels) && evidence.textContent.includes(screenshotReport.advice.nextDayPlan) &&
    evidence.textContent.includes(screenshotReport.advice.marketOutlook) && !get('analysisMeta').querySelector('details').open);
  const sources = get('analysisMeta').querySelector('.backdrop-sources');
  sources.querySelector('summary').click();
  sources.querySelector('button').click();
  assertThat('dated overseas closes and only allowlisted public source actions are displayed', sources.open &&
    sources.textContent.includes('当地 2026-09-30 收盘 100 点，较前收盘 -1.15%') &&
    sources.querySelectorAll('button').length === 1 && sources.textContent.includes('<script>测试不可信标题</script>') &&
    !sources.querySelector('script') && deviceActions.includes('https://www.federalreserve.gov/newsevents/pressreleases/monetary20260930a.htm'));
  assertThat('comparable history shows target first, lower-risk label, dated period, percent units and positive drawdown magnitudes',
    comparison && comparison.caption.textContent.includes('2026-08-03 至 2026-09-30 · 42 个交易日') &&
    comparison.tHead.textContent.includes('最大回撤幅度') && comparison.tBodies[0].rows.length === 2 &&
    comparison.tBodies[0].rows[0].cells[0].textContent.includes(buy.code + '目标股') &&
    comparison.tBodies[0].rows[0].cells[1].textContent === '+2.75%' && comparison.tBodies[0].rows[0].cells[3].textContent === '7.93%' &&
    comparison.tBodies[0].rows[1].cells[0].textContent.includes('区间内较稳') && comparison.tBodies[0].rows[1].cells[1].textContent === '-1.80%' &&
    comparison.tBodies[0].rows[1].cells[2].textContent === '13.02%');
  get('resultBack').click();
  tradeCheck.receiveFields(buy);
  assertThat('full local OCR still permits direct screenshot advice', !screenshotAction.hidden && !screenshotAction.disabled);
  get('manualToggle').click();
  fill('code', '000001');
  screenshotAction.click();
  tradeCheck.screenshotReviewStarted();
  const strategy = {decision:'先调整卖出股数', quantity:'拟卖 300 股，可卖 200 股。本次 0 股。',shares:0,
    timing:'调整股数后用新报价复核。', invalidation:'可卖额度发生变化时重新核对。', phase:'连续竞价'};
  Date.now = () => scanTime;
  tradeCheck.screenshotReviewFinished({...screenshotReport,
    advice:{...screenshotReport.advice, decisionTitle:strategy.decision, strategy}, meta: {...screenshotReport.meta,
    marketRadar:scan, screenerSummary:'同步量价存在分歧', relativeStrengthSummary:'对标指数样本', sectorBuyingSummary:'已核实的同业记录',
    orderComparison:{summary:'同窗回收三分之一，换手率 1.9%'},
    imageOrder: {side: '卖出', code: '600001', price: 12.3, quantity: 300}, peerHistory: {available: false, rows: []}}}, null);
  Date.now = originalNow;
  assertThat('independent candidates and measured context coexist with a sell decision',
    get('analysisSections').textContent.includes('候选甲 600001') && get('analysisSections').textContent.includes('对标指数样本') &&
    get('analysisSections').textContent.includes('已核实的同业记录') && get('reportTitle').textContent === strategy.decision);
  assertThat('historical and supporting indicators remain accessible under the conclusion',
    get('reportEvidence').textContent.includes('同步量价存在分歧') &&
    get('reportEvidence').textContent.includes('对标指数样本') &&
    get('reportEvidence').textContent.includes('同窗回收三分之一，换手率 1.9%'));
  assertThat('sell report uses only observed image order without overwriting manual edits', !get('resultPage').hidden &&
    get('code').value === '000001' && get('screenshotOrder').textContent.includes('600001') &&
    get('screenshotOrder').textContent.includes('12.3 元 · 300 股') && !get('screenshotOrder').textContent.includes('000001') &&
    get('reportTitle').textContent === strategy.decision && get('analysisSections').querySelector('.decision-line').textContent.includes('0 股') &&
    get('analysisSections').textContent.includes(strategy.timing) && get('localDetails').hidden);
  assertThat('insufficient measured peers leave a plain explanation without a stale comparison or labels',
    !get('reportEvidence').querySelector('.peer-history:not(.trend-overview)') && get('analysisSections').textContent.includes('缺少目标股与同业') &&
    !get('analysisSections').textContent.includes('区间内较稳'));
  get('resultBack').click();
  const rotation = {alternatives:[{name:'候选乙',code:'600002',sector:'行业乙',sectorCode:'BK0002'}],validUntilMs:expiry,
    summary:'首选行业乙的候选乙（600002）。',holdingPlan:'先核对可卖数量与原退出条件。'};
  for (const expired of [false,true]) {
    screenshotAction.click();
    tradeCheck.screenshotReviewStarted();
    Date.now = () => expired ? expiry : scanTime;
    const rotationStrategy = {...strategy,decision:'暂停加仓，评估换仓',quantity:'原单 0 股',shares:0,rotation};
    tradeCheck.screenshotReviewFinished({...screenshotReport,advice:{...screenshotReport.advice,decisionTitle:rotationStrategy.decision,
      strategy:rotationStrategy,rotation,summary:rotation.summary,actions:[rotation.summary,rotation.holdingPlan]}},null);
    const panel = get('analysisSections').querySelector('.rotation-plan');
    assertThat('rotation is prominent until expiry, then names and old sizes leave the report',
      expired ? !panel && get('reportTitle').textContent.includes('已过期') &&
        !get('analysisSections').textContent.includes('候选乙') && !get('gptReport').querySelector('.decision-quantity').textContent.includes('0 股') :
        panel && !panel.closest('details') && panel.textContent.includes('行业乙的候选乙（600002）') &&
        panel.textContent.includes(rotation.holdingPlan));
    Date.now = originalNow;
    get('resultBack').click();
  }
  function completeImageReport(order, strategy, evidence) {
    screenshotAction.click();
    tradeCheck.screenshotReviewStarted();
    tradeCheck.screenshotReviewFinished({
      advice:{...screenshotReport.advice,summary:strategy.timing,decisionTitle:strategy.decision,strategy},
      meta:{...mockResult.meta,screenshotReview:true,imageOrder:order,...evidence}
    },null);
  }
  const closedOrder = {code:buy.code,side:'买入',type:'未确认',price:10,quantity:800};
  const closedStrategy = {decision:'等待下个交易时段',quantity:'拟买 800 股，本次新增 0 股。',shares:0,
    phase:'收盘后',buyReady:false,timing:'已收盘，下次开盘先核对委托类型。'};
  const observation = {code:buy.code,available:true,qualified:true,observationOnly:true,entry:10,stop:9,target:12.85,
    ratio:2.85,asOf:'2026-11-30',priceBasis:'截图输入价，委托类型待核对'};
  const checkWithPayoff = orderPayoff => window.ReportChecks.forReport({advice:{},meta:{orderPayoff}},closedOrder)
    .find(item => item.label === '收益风险比')?.status;
  assertThat('a low measured payoff fails, while wrong-symbol, inconsistent and absent data remain unknown',
    checkWithPayoff({...observation,target:11.5,ratio:1.5,qualified:false}) === 'fail' &&
    checkWithPayoff({...observation,code:'000001'}) === 'unknown' &&
    checkWithPayoff({...observation,ratio:9.99}) === 'unknown' && checkWithPayoff(null) === 'unknown');
  const closeTime = '2026-11-30T15:00:00+08:00';
  const nextAuction = Date.parse('2026-12-01T09:15:00+08:00');
  const closeBasis = {targetCode:closedOrder.code,date:'2026-11-30'};
  const betterPeer = {code:'600002', name:'同行乙', sector:'行业乙', advantage:'同区间最大回撤比原股小 3.2 个百分点。'};
  Date.now = () => Date.parse(closeTime) + 60 * 60000;
  completeImageReport(closedOrder,closedStrategy,{orderPayoff:observation,
    orderAlternatives:{status:'close',targetCode:closedOrder.code,asOf:closeTime,validUntilMs:nextAuction,
      rows:[{...betterPeer,code:closedOrder.code},betterPeer,betterPeer]},
    marketFreshness:'收盘后快照',marketAsOf:closeTime,generatedAt:new Date(Date.now()).toISOString()});
  const alternatives = get('orderAlternatives');
  assertThat('close comparison follows the decision, removes self and duplicates, and shows dated local advantages',
    alternatives.previousElementSibling === get('orderTradePoint') && get('orderTradePoint').previousElementSibling === get('orderSector') &&
    get('orderSector').previousElementSibling.classList.contains('decision-line') &&
    !alternatives.closest('details') &&
    alternatives.querySelectorAll('.alternative-stock').length === 1 && alternatives.textContent.includes('同行乙 600002') &&
    alternatives.textContent.includes('行业乙') && alternatives.textContent.includes(betterPeer.advantage) &&
    alternatives.textContent.includes('收盘观察 · 2026-11-30'));
  const closedChecks = get('reportChecks');
  assertThat('closed buy keeps the actual zero-share decision visible',
    !closedChecks.hidden && get('gptReport').querySelector('.decision-quantity').textContent.includes('0 股') &&
    !get('gptReport').querySelector('.decision-quantity').textContent.includes('800 股'));
  const space = reportCheck(/收益风险比/,'pass');
  assertThat('space, tradability and order type can have three different outcomes on the same buy',
    space && space.textContent.includes('2.85') && reportCheck(/交易时机/,'fail') && reportCheck(/委托类型/,'unknown'));
  assertThat('check details open independently of the full analysis',
    space.tagName === 'DETAILS' && !space.open && !get('reportEvidence').open);
  space.querySelector('summary').click();
  assertThat('check opens without revealing full commentary', space.open && !get('reportEvidence').open);
  get('reportEvidence').querySelector('summary').click();
  assertThat('full scenarios still available on demand',
    get('reportEvidence').open && get('reportEvidence').textContent.includes(screenshotReport.advice.nextDayPlan));
  assertThat('screenshot with unconfirmed order type cannot simulate cash at the observed price',
    get('portfolioWhatIf').textContent.includes('限价') && !get('whatIfAssets'));
  get('resultBack').click();
  const repriced = [];
  window.AndroidHost.refreshScreenshotAlternatives = (raw,token) => repriced.push({basis:JSON.parse(raw),token});
  const closePeer = {status:'peers',session:'close',targetCode:closedOrder.code,asOf:closeBasis.date,
    validUntilMs:nextAuction,reason:'收盘同业风险观察，下一时段入场条件待核。',rows:[betterPeer]};
  completeImageReport(closedOrder,closedStrategy,{orderAlternatives:closePeer,orderAlternativeBasis:closeBasis});
  assertThat('after-close peer survives beyond three minutes', get('orderAlternatives').textContent.includes(betterPeer.advantage));
  const visitFromReport = () => get('orderAlternatives').querySelector('button').click();
  const returnFromPicks = () => get('returnToOrderReport').click();
  const orderApiCalls = screenshotPrompts + requests.length;
  visitFromReport(); returnFromPicks();
  assertThat('only a real same-day update can request a new local comparison', !repriced.length);
  visitFromReport();
  get('discoveryRefresh').click();
  const requestedRefresh = picks.at(-1);
  tradeCheck.pickPoolResult({screen:{...poolScreen,date:closeBasis.date},history:{rows:[]}},'',requestedRefresh.id);
  returnFromPicks();
  assertThat('return after a matching screen refresh requests only that stock and date',
    repriced.length === 1 && repriced[0].basis.targetCode === closedOrder.code && repriced[0].basis.date === closeBasis.date);
  const newPeer = {...betterPeer,code:'600005',name:'收盘更新股'};
  window.OrderAlternatives.receive(repriced[0].token,{...closePeer,status:'close',rows:[newPeer]});
  assertThat('fresh local results replace candidates without changing the original order or making GPT calls',
    get('orderAlternatives').textContent.includes(newPeer.name) && !get('orderAlternatives').textContent.includes(betterPeer.name) &&
    get('reportTitle').textContent === closedStrategy.decision && screenshotPrompts + requests.length === orderApiCalls);
  visitFromReport();
  Date.now = () => nextAuction;
  returnFromPicks();
  assertThat('returning at the next auction removes prior closing comparisons', !get('orderAlternatives').querySelector('.alternative-stock'));
  get('resultBack').click();
  completeImageReport(closedOrder,closedStrategy,{orderAlternatives:{...closePeer,status:'close',validUntilMs:null}});
  assertThat('a close result missing its deadline never renders a candidate', !get('orderAlternatives').querySelector('.alternative-stock'));
  get('resultBack').click();
  const morning = '2026-12-03T11:30:00+08:00', reopen = Date.parse('2026-12-03T13:00:00+08:00');
  Date.now = () => Date.parse('2026-12-03T12:12:00+08:00');
  const brokerOrder = {...closedOrder,code:'002736',quantity:300,price:12.50};
  const lunchStrategy = {...closedStrategy,decision:'排除买入及加仓',phase:'午休',timing:'午后复核。'};
  const activity = {code:brokerOrder.code,state:'block',max6Pct:7,max2Pct:3,sessions6:123,expected6:123,sessions2:40,expected2:40};
  const board = {code:'BK0473',name:'证券',available:true,asOf:'2026-12-02',direction:'向上',position:'上方',ma5:1090};
  const trends = {asOf:board.asOf,stock:{code:brokerOrder.code,name:'国信证券'},sector:board};
  const priorClose = '2026-12-02T15:00:00+08:00';
  const recovery = {available:true,subjectCode:board.code,referenceCode:'000300',marketCode:'000300',asOfMs:Date.parse(priorClose),referenceAsOfMs:Date.parse(priorClose),
    subject:{recoveredPct:35,reboundPct:1},reboundGapPp:-1.5};
  const measuredBoard = {code:brokerOrder.code,sectorCode:board.code,sectorName:board.name,marketCode:'000300',basis:'已完成收盘',
    asOf:priorClose,benchmarkCode:'000300',sectorRecovery:recovery};
  const middayPool = {targetCode:brokerOrder.code,status:'peers',session:'reference',asOf:'2026-12-02',validUntilMs:reopen,
    rows:[{...betterPeer,sector:board.name,relation:'sameSector'}]};
  const midday = {activityScreen:activity,trends,orderComparison:measuredBoard,marketFreshness:'午间快照',marketAsOf:morning,
    tradePoint:{code:brokerOrder.code,side:'买入',state:'watch',price:'参考 8.99 元',validUntilMs:reopen},
    generatedAt:new Date(Date.now()).toISOString(),orderAlternatives:middayPool};
  completeImageReport(brokerOrder,lunchStrategy,midday);
  assertThat('a lunch-time exclusion explains the stock hard rule first while its sector can still pass',
    get('reportTitle').textContent===lunchStrategy.decision && get('analysisSummary').textContent.includes('国信证券未过活跃度门槛') &&
    get('analysisSummary').textContent.includes('6 个月') &&
    !get('analysisSummary').textContent.includes('午休') && get('orderSector').textContent.includes('所属板块 · 证券') &&
    get('orderSector').textContent.includes('五日趋势通过') && get('orderSector').textContent.includes('修复') &&
    get('orderSector').textContent.includes('落后 1.5 个百分点') &&
    get('orderTradePoint').textContent.includes('本次无买点') && !get('orderTradePoint').textContent.includes('8.99') &&
    get('orderAlternatives').textContent.includes('同板块') && get('orderAlternatives').textContent.includes('仅观察') &&
    !get('orderAlternatives').textContent.includes('13:00') && !get('orderAlternatives').textContent.includes('午盘'));
  Date.now = () => reopen;
  document.dispatchEvent(new Event('visibilitychange'));
  assertThat('lunch names leave at 13:00 while the original stock hard rule stays', !get('orderAlternatives').querySelector('.alternative-stock') &&
    get('analysisSummary').textContent.includes('活跃度门槛'));
  get('resultBack').click();
  Date.now = () => reopen - 20*60000;
  completeImageReport(brokerOrder,lunchStrategy,{...midday,trends:{...trends,sector:{...board,position:'下方'}},
    orderAlternatives:{...middayPool,status:'none',reason:'暂无满足相对强度和防追高条件的同业备选。',rows:[]}});
  assertThat('weak sector can wait and a missing qualifying peer has an explicit reason',get('orderSector').textContent.includes('先等板块企稳') &&
    !get('orderAlternatives').querySelector('.alternative-stock') && get('orderAlternatives').textContent.includes('暂无满足'));
  get('resultBack').click();
  completeImageReport(brokerOrder,lunchStrategy,{...midday,trends:{...trends,sector:{...board,code:'BK0999',name:'错误行业'}},
    orderAlternatives:{...middayPool,status:'peers',asOf:'2026-12-02',reason:'近60日风险比较，入场待核。'}});
  assertThat('lunch historical peer stays an observation and conflicting sector identity cannot be displayed',
    get('orderAlternatives').textContent.includes('同业历史风险比较') && get('orderAlternatives').textContent.includes('仅观察') &&
    get('orderSector').textContent.includes('行业代码未对齐') && !get('orderSector').textContent.includes('错误行业'));
  get('resultBack').click();
  const hongta = {...closedOrder,code:'601236'};
  const noOverlap = {code:hongta.code,side:'买入',state:'watch',headline:'当前无合适买价',
    trigger:'站稳五日线并高于风险参考位的最低价 6.38 元，已高于风险收益比或原限价允许的最高价 6.37 元。',
    timing:'下一时段重新核对。',validUntilMs:reopen};
  completeImageReport(hongta,closedStrategy,{marketFreshness:'午间快照',marketAsOf:morning,tradePoint:noOverlap});
  assertThat('non-trading hours do not hide a measured empty price range or suggest a tradable order',
    get('orderTradePoint').querySelector('h3').textContent.includes(noOverlap.headline) &&
    get('orderTradePoint').textContent.includes('最低价 6.38 元') && get('orderTradePoint').textContent.includes('最高价 6.37 元'));
  get('resultBack').click();
  Date.now = () => scanTime;
  const enteredAt = new Date(scanTime).toISOString();
  const peers = {status:'peers',targetCode:closedOrder.code,asOf:'2026-11-27',validUntilMs:scanTime+30000,
    reason:'近60日风险比较，入场条件待核。', rows:[betterPeer]};
  completeImageReport(closedOrder,closedStrategy,{orderAlternatives:peers});
  assertThat('historical peer advantages are explicitly separated from a verified entry',
    get('orderAlternatives').textContent.includes('同业历史风险比较') && get('orderAlternatives').textContent.includes('仅观察') &&
    get('orderAlternatives').textContent.includes(betterPeer.advantage));
  get('resultBack').click();
  const intraAlternatives = {status:'watchPeers',session:'live',targetCode:closedOrder.code,asOf:enteredAt,
    validUntilMs:scanTime+180000,rows:[{...betterPeer,relation:'sameSector',entryEligible:false,advantage:'同刻涨幅较原股高 0.8 个百分点。',
      entryChecks:[{label:'活跃度',status:'pass'},{label:'价格空间',status:'unknown'},
        {label:'同刻量比',status:'fail',detail:'0.62 倍'},{label:'观察价区间',status:'pass',detail:'该股 6.41 元至 6.45 元'}],
      nextCheck:'下一根完整五分钟线复核量比。'},
      {...betterPeer,code:'600007',name:'同行丙',relation:'sameSector',entryEligible:false,entryChecks:[
        {label:'分时量',status:'fail',detail:'0.62 倍'},
        {label:'观察价区间',status:'fail',priority:'blocking',detail:'趋势最低 6.38 元，空间最高 6.37 元。'}],
      nextCheck:'当前无合适买价。等五日线、目标位或风险位更新后再算。'}]};
  const buyPoint = {code:closedOrder.code,side:'买入',state:'watch',price:'观察参考 9.87 元',timing:'下一根完整5分钟后复核。',
    trigger:'个股重新站上分时均价。',trend:'大盘企稳、板块放量。',invalidation:'跌破前低。',validUntilMs:scanTime+30000};
  const refreshedBoard = {...board,asOf:'2026-11-27'};
  const sectorQuoteAt = scanTime-170000;
  completeImageReport(closedOrder,{...closedStrategy,phase:'连续竞价'},{
    marketFreshness:'盘中快照',marketAsOf:enteredAt,orderAlternatives:intraAlternatives,tradePoint:buyPoint,
    trends:{asOf:refreshedBoard.asOf,sector:refreshedBoard,stock:{code:closedOrder.code}},
    orderComparison:{...measuredBoard,code:closedOrder.code,basis:'盘中快照',asOf:enteredAt,
      sectorRecovery:{...recovery,asOfMs:sectorQuoteAt,referenceAsOfMs:sectorQuoteAt},
      boardParticipation:{sectorCode:board.code,verified:12,stable:9,supportAmountPct:70,asOfMs:scanTime,validUntilMs:scanTime+20000}}});
  assertThat('continuous-session strength without a qualified entry is watch only',
    get('orderAlternatives').textContent.includes('同板块') && get('orderAlternatives').textContent.includes('仅观察') &&
    !get('orderAlternatives').textContent.includes('可复核入场') && get('orderAlternatives').textContent.includes('0.8 个百分点'));
  const peerPanel = get('orderAlternatives'), peerChecks = peerPanel.querySelector('details');
  const gapRow = peerPanel.querySelectorAll('.alternative-stock')[1];
  assertThat('entry conclusion and first failed check precede the closed numeric evidence',
    peerPanel.querySelector('.alternative-content').firstElementChild.textContent.includes('暂无通过入场核验') &&
    peerPanel.querySelector('.alternative-next').textContent.includes('同刻量比未通过') &&
    peerPanel.querySelector('.alternative-next').textContent.includes('五分钟线') && !peerChecks.open &&
    !peerPanel.textContent.includes(buyPoint.price));
  assertThat('an empty price range names both limits above the fold even when volume also fails',
    gapRow.querySelector('.alternative-range').textContent.includes('趋势最低 6.38 元，空间最高 6.37 元') &&
    gapRow.querySelector('.alternative-next').textContent.includes('观察价区间未通过。当前无合适买价') &&
    !gapRow.querySelector('.alternative-range').closest('details'));
  peerChecks.querySelector('summary').click();
  assertThat('all candidate evidence opens on demand in its own row', peerChecks.open && peerChecks.textContent.includes('0.62 倍') &&
    peerChecks.textContent.includes('观察价区间') && peerChecks.textContent.includes('6.45 元') && !get('reportEvidence').open);
  const buyPointView = get('orderTradePoint');
  assertThat('watch buy point labels its reference, trigger, linked conditions, timing and invalidation',
    [buyPoint.price,buyPoint.timing,buyPoint.trigger,buyPoint.trend,buyPoint.invalidation,'仅观察'].every(t => buyPointView.textContent.includes(t)));
  const repairCheck = reportCheck(/板块修复/,'fail');
  assertThat('sector recovery and current member breadth are both dated', repairCheck && get('orderSector').textContent.includes('降低选股优先级') &&
    get('orderSector').textContent.includes('9 只企稳'));
  repairCheck.querySelector('summary').click();
  Date.now = () => scanTime+10000;
  document.dispatchEvent(new Event('visibilitychange'));
  assertThat('older recovery proof expires in both the sector and the open check while fresher breadth remains',
    reportCheck(/板块修复/,'unknown')?.open && !get('orderSector').textContent.includes('降低选股优先级') &&
    get('orderSector').textContent.includes('9 只企稳') && get('orderTradePoint').textContent.includes('9.87'));
  Date.now = () => scanTime+30001;
  document.dispatchEvent(new Event('visibilitychange'));
  assertThat('a price expires separately from its original order and alternatives',
    !buyPointView.textContent.includes('9.87') && buyPointView.textContent.includes('已过期') &&
    !get('orderSector').textContent.includes('9 只企稳') &&
    get('orderAlternatives').querySelector('.alternative-stock') && get('reportTitle').textContent === closedStrategy.decision);
  get('resultBack').click();
  Date.now = () => scanTime;
  completeImageReport(closedOrder,{...closedStrategy,phase:'连续竞价'},{
    marketFreshness:'盘中快照',marketAsOf:enteredAt,tradePoint:{...buyPoint,code:'600099'},orderAlternatives:{...intraAlternatives,status:'live',
      rows:[{...betterPeer,relation:'otherSector',entryEligible:true,entryChecks:[{label:'分时量价',status:'pass'},
          {label:'观察价区间',status:'pass',detail:'9.11–9.20 元，现价 9.16 元。'},{label:'换入仓位',status:'unknown'}]},
        {...betterPeer,code:'601001',name:'同行丙',entryEligible:true,entryChecks:[{label:'分时量价',status:'fail'}]}]}});
  assertThat('independently qualified alternative shows its entry status and sector relation while leaving the original shares alone',
    get('orderAlternatives').textContent.includes('其他板块') && get('orderAlternatives').textContent.includes('可复核入场') &&
    get('orderAlternatives').querySelector('.alternative-conclusion').textContent.includes('1 只可复核入场') &&
    get('orderAlternatives').querySelectorAll('.alternative-stock')[1].textContent.includes('仅观察') &&
    get('gptReport').querySelector('.decision-quantity').textContent.includes('0 股') &&
    get('orderTradePoint').textContent.includes('买点 · 待核实') && !get('orderTradePoint').textContent.includes('9.87'));
  get('resultBack').click();
  completeImageReport(closedOrder,closedStrategy,{orderAlternatives:{...peers,targetCode:'000099'}});
  assertThat('comparison for another original stock cannot populate the report',
    !get('orderAlternatives').querySelector('.alternative-stock') && get('orderAlternatives').textContent.includes('数据不足'));
  get('resultBack').click();
  completeImageReport(closedOrder,closedStrategy,{orderAlternatives:{status:'none',targetCode:closedOrder.code,
    reason:'大盘走弱，暂无通过筛选的备选股。', rows:[betterPeer]}});
  assertThat('no verified choice displays the local reason and no leftover names',
    !get('orderAlternatives').querySelector('.alternative-stock') && get('orderAlternatives').textContent.includes('大盘走弱'));
  get('resultBack').click();
  const whatIfOrder = {...closedOrder,type:'限价',price:10,quantity:1000,assets:100000,
    holding:3000,heldShares:300,availableCashYuan:45000};
  const whatIfMeta = {marketFreshness:'盘中快照',marketAsOf:enteredAt,generatedAt:enteredAt,
    trends:{stock:{available:true,code:buy.code,asOf:'2026-11-27',atr5:.5}}};
  completeImageReport(whatIfOrder, {...closedStrategy,phase:'连续竞价'}, whatIfMeta);
  const scenario = get('portfolioWhatIf');
  const whatIfCalls = {images:screenshotPrompts, reports:requests.length};
  scenario.querySelector('summary').click();
  const result = get('whatIfResults');
  assertThat('sector holdings start unknown even with a verified holding in the stock',
    scenario.open && get('whatIfAssets').value === '100000' && get('whatIfSector').value === '' &&
    !result.querySelector('.whatif-row'));
  scenario.querySelector('.whatif-quickfill').click();
  assertThat('one-tap quickfill populates single-stock sector value', get('whatIfSector').value === '3000' &&
    result.querySelectorAll('.whatif-row').length === 2);
  assertThat('ATR uses shares, distinguishing the requested increase from the entire stock holding',
    scenario.textContent.includes('500 元') && scenario.textContent.includes('650 元'));
  fill('whatIfSector', '20000');
  const rows = [...result.querySelectorAll('.whatif-row')];
  assertThat('zero recommendation retains the existing exposure; original order is distinctly hypothetical',
    rows.length === 2 && rows[0].textContent.includes('建议新增 0 股') && rows[0].textContent.includes('20.00%') &&
    rows[0].textContent.includes('600 元（0.60%）') && rows[1].textContent.includes('按原委托新增 1000 股') &&
    rows[1].textContent.includes('30.00%') && rows[1].textContent.includes('900 元（0.90%）') &&
    get('gptReport').querySelector('.decision-quantity').textContent.includes('0 股'));
  fill('whatIfSector', '1800');
  assertThat('understated sector market value invalidates both totals', !result.querySelector('.whatif-row') &&
    result.textContent.includes('本股市值'));
  fill('whatIfSector', '20000'); fill('whatIfAssets', '');
  assertThat('missing assets withdraw amounts and local edits send no additional model request',
    !result.querySelector('.whatif-row') && requests.length === whatIfCalls.reports && screenshotPrompts === whatIfCalls.images);
  get('resultBack').click();
  const entryStrategy = {decision:'按计划试仓',shares:100,quantity:'本次可买 100 股。',phase:'连续竞价',
    buyReady:true,sellReady:false,timing:'连续竞价，复核限价后执行计划。'};
  completeImageReport({...closedOrder,type:'限价'},entryStrategy,{marketFreshness:'盘中快照',marketAsOf:enteredAt,generatedAt:enteredAt,
    orderPayoff:{...observation,priceBasis:'委托限价',observationOnly:false,asOf:'2026-11-27'}});
  assertThat('new verified buy replaces both the quantity and earlier closed-session checks',
    get('gptReport').querySelector('.decision-quantity').textContent.includes('100 股') && reportCheck(/交易时机/,'pass') &&
    reportCheck(/委托类型/,'pass') && !get('reportEvidence').open &&
    !get('gptReport').textContent.includes(closedStrategy.timing));
  assertThat('next report does not inherit assets, sector holdings or ATR from the previous order',
    get('whatIfAssets').value === '' && get('whatIfSector').value === '' &&
    !get('portfolioWhatIf').textContent.includes('650 元'));
  get('portfolioWhatIf').querySelector('summary').click();
  fill('whatIfAssets', '80000'); fill('whatIfSector', '10000');
  Date.now = () => scanTime + 180001;
  document.dispatchEvent(new Event('visibilitychange'));
  assertThat('returning to the page after expiry withdraws the previously actionable quantity and passes while keeping user what-if inputs',
    get('reportTitle').textContent.includes('已过期') && !get('gptReport').textContent.includes('100 股') &&
    !get('reportChecks').querySelector('[data-status="pass"]') &&
    get('whatIfAssets').value === '80000' && get('whatIfSector').value === '10000');
  get('resultBack').click();
  Date.now = () => scanTime;
  const sellOrder = {code:'600001',side:'卖出',type:'限价',price:12.3,quantity:300,heldShares:500,sellableShares:400};
  const exitStrategy = {decision:'按已触发的退出计划核对',shares:300,quantity:'本次可卖 300 股。',phase:'连续竞价',
    buyReady:false,sellReady:true,timing:'可卖股数已核实，按退出计划处理。'};
  completeImageReport(sellOrder,exitStrategy,{marketFreshness:'盘中快照',marketAsOf:enteredAt,generatedAt:enteredAt,
    marketRadar:{state:'watch',expired:true,live:false,asOf:enteredAt},activityScreen:{...activity,code:sellOrder.code},
    tradePoint:{code:sellOrder.code,side:'卖出',state:'conditional',price:'退出计划参考 12.12 元',trigger:'个股跌破计划价。',
      trend:'板块相对大盘走弱。',timing:'当前完整5分钟后复核。',invalidation:'回到计划价上方。',validUntilMs:scanTime+120000},
    orderAlternatives:{status:'live',targetCode:sellOrder.code,asOf:enteredAt,validUntilMs:scanTime+30000,rows:[betterPeer]}});
  assertThat('verified sell uses sell timing and sellable shares without inherited buy tests',
    get('gptReport').querySelector('.decision-quantity').textContent.includes('300 股') &&
    reportCheck(/交易时机/,'pass') && reportCheck(/可卖股数/,'pass') &&
    !get('reportChecks').textContent.includes('历史活跃度') && !get('reportChecks').textContent.includes('2.85'));
  assertThat('buy exposure panel is absent on a sell report', !get('portfolioWhatIf'));
  assertThat('sell keeps the exit instruction next to an independent watchlist',
    get('orderTradePoint').textContent.includes('卖点 · 按条件复核') && get('orderTradePoint').textContent.includes('12.12') &&
    get('reportTitle').textContent === exitStrategy.decision && get('orderAlternatives').textContent.includes('卖出后可观察') &&
    get('orderAlternatives').textContent.includes(betterPeer.advantage) &&
    get('orderAlternatives').textContent.includes('仅观察') && !get('orderAlternatives').textContent.includes('可复核入场'));
  Date.now = () => scanTime + 30001;
  document.dispatchEvent(new Event('visibilitychange'));
  assertThat('expired candidate evidence is withdrawn independently of the sell decision',
    !get('orderAlternatives').querySelector('.alternative-stock') && get('orderAlternatives').textContent.includes('已过期') &&
    get('reportTitle').textContent === exitStrategy.decision && get('gptReport').querySelector('.decision-quantity').textContent.includes('300 股'));
  const imageCallsBeforePicks = screenshotPrompts;
  get('orderAlternatives').querySelector('button').click();
  assertThat('watchlist link opens the stock center', !get('radarPage').hidden && !get('returnToOrderReport').hidden);
  get('returnToOrderReport').click();
  assertThat('stock center back restores the report without requesting analysis again',
    !get('resultPage').hidden && get('reportTitle').textContent === exitStrategy.decision && screenshotPrompts === imageCallsBeforePicks &&
    !get('orderAlternatives').querySelector('.alternative-stock'));
  get('resultBack').click();
  completeImageReport({...sellOrder,heldShares:null,sellableShares:null},{decision:'达到卖出条件，股数待核对',
    quantity:'可提交股数待核对，还缺当前持仓和可卖股数。',upperBoundShares:300,phase:'连续竞价',sellReady:true,timing:'核对可卖余额。'},
    {marketFreshness:'盘中快照',marketAsOf:enteredAt,tradePoint:{code:sellOrder.code,side:'卖出',state:'watch',
      headline:'退出计划待核',trigger:'先核对券商可卖余额。本次可提交股数尚未确认。'}});
  assertThat('unknown holdings and sellable balance never turn a theoretical ceiling into an executable sell',
    get('gptReport').querySelector('.decision-quantity').textContent.includes('股数待核实 · 测算上限 300 股') &&
    get('orderTradePoint').textContent.includes('退出计划待核') && get('orderTradePoint').textContent.includes('可提交股数尚未确认') &&
    !get('gptReport').classList.contains('report-go'));
  get('resultBack').click();
  Date.now = originalNow;
  screenshotAction.click();
  tradeCheck.screenshotReviewStarted();
  tradeCheck.screenshotReviewFinished(null, '请裁剪出一笔委托后重试。');
  assertThat('unreadable ticket asks to crop beside the action and allows retry', !get('orderPage').hidden &&
    !screenshotAction.disabled && !status.hidden && status.textContent.includes('裁剪') && get('orderError').hidden);
  screenshotAction.click();
  tradeCheck.screenshotReviewStarted();
  const imageAttempts = screenshotPrompts, manualCode = get('code').value;
  const phoneNetwork = '手机未能连接 OpenAI API。请检查网络和手机代理后重试。';
  tradeCheck.screenshotReviewFinished(null, phoneNetwork);
  assertThat('network failure is visible beside the active screenshot without a new request',
    !get('orderPage').hidden && !get('showImage').hidden && status.textContent === phoneNetwork &&
    status.classList.contains('error') && !status.hidden && screenshotAction.textContent === '重新分析这张截图' &&
    !screenshotAction.disabled && screenshotPrompts === imageAttempts && get('code').value === manualCode);
  screenshotAction.click();
  tradeCheck.screenshotReviewStarted();
  assertThat('same-image retry clears the previous error and sends once', screenshotPrompts === imageAttempts + 1 &&
    !status.classList.contains('error') && !status.textContent.includes('代理') && screenshotAction.disabled);
  tradeCheck.screenshotReviewFinished(mockResult, null);
  assertThat('regular review cannot be mistaken for screenshot advice', !get('orderPage').hidden && status.textContent.includes('未取得完整'));
  screenshotAction.click();
  tradeCheck.screenshotReviewStarted();
  assertThat('back can cancel an in-flight screenshot review', tradeCheck.handleBack() && !screenshotAction.disabled &&
    deviceActions.includes('cancel screenshot'));
  tradeCheck.screenshotReviewFinished(screenshotReport, null);
  assertThat('late screenshot response ignored after cancellation', get('resultPage').hidden);
  screenshotAction.click();
  tradeCheck.screenshotReviewStarted();
  share({code: '000001'});
  tradeCheck.screenshotReviewFinished(screenshotReport, null);
  assertThat('late screenshot response ignored after new share', get('resultPage').hidden && get('code').value === '000001' && status.hidden);
  screenshotAction.click();
  tradeCheck.screenshotReviewStarted();
  get('manualToggle').click();
  document.querySelector('input[name="side"][value="卖出"]').click();
  fill('price', '9');
  fill('quantity', '100');
  submit('orderForm');
  tradeCheck.screenshotReviewFinished(screenshotReport, null);
  assertThat('manual submit can supersede screenshot analysis', !get('resultPage').hidden && get('gptReport').hidden &&
    !get('orderSummary').hidden && !get('localDetails').hidden && get('screenshotOrder').hidden && requests.length === 0);
  mode = 'phone';
  hasKey = false;
  deviceActions.length = 0;
  share({});
  get('openRules').click();
  tradeCheck.newShare();
  assertThat('incoming share opens an editable order before OCR completes', !get('orderPage').hidden &&
    !get('code').matches(':disabled') && !get('quantity').matches(':disabled'));
  document.querySelector('input[name="side"][value="卖出"]').click();
  fill('price', '12.50');
  fill('quantity', '50');
  fill('quantity', '');
  tradeCheck.receiveFields(buy);
  assertThat('OCR only fills untouched fields and preserves intentional deletions',
    get('code').value === buy.code && get('price').value === '12.50' && get('quantity').value === '' &&
    !get('sellPlan').hidden && get('shareStatus').textContent.includes('已填入证券代码。已保留手动修改。'));
  tradeCheck.newShare();
  get('market').click();
  tradeCheck.receiveFields(buy);
  assertThat('manual market order keeps the price empty and disabled', get('market').checked &&
    get('price').value === '' && get('price').disabled && get('quantity').value === buy.quantity);
  share({code: '000001'});
  assertThat('partial recognition names the filled field and resets old data', get('code').value === '000001' &&
    get('price').value === '' && get('quantity').value === '' && !document.querySelector('input[name="side"]:checked') &&
    get('shareStatus').textContent.includes('已填入证券代码。') && !get('showImage').hidden);
  get('showImage').click();
  share({});
  assertThat('readable text without a single order explains which image to choose',
    get('shareStatus').textContent.includes('单笔委托') && get('pickImage').textContent.includes('重试') && !get('showImage').hidden);
  get('pickImage').click();
  assertThat('preview and retry use native image actions', deviceActions.includes('image preview') && deviceActions.includes('image picker'));
  for (const [reason, hasImage, description] of [
    ['missing', false, '未取得单张截图'], ['unreadable', false, '无法读取'],
    ['noText', true, '未识别到文字'], ['ocr', true, '未能完成文字识别']
  ]) {
    tradeCheck.newShare();
    fill('code', buy.code);
    tradeCheck.shareFailed(hasImage, reason);
    assertThat('actionable share failure ' + reason, get('shareStatus').textContent.includes(description) &&
      get('showImage').hidden === !hasImage && get('code').value === buy.code && !get('code').matches(':disabled'));
  }
  tradeCheck.newShare();
  document.querySelector('input[name="side"][value="买入"]').click();
  fill('code', '000001');
  fill('price', '10');
  fill('quantity', '200');
  submit('orderForm');
  tradeCheck.receiveFields(buy);
  assertThat('confirmed manual order can proceed during OCR and ignores its late response',
    !get('resultPage').hidden && get('code').value === '000001' && get('quantity').value === '200' && requests.length === 0);
  share(buy);
  assertThat('new screenshot fills all fields and waits for human confirmation', !get('orderPage').hidden &&
    !get('buyPlan').hidden && get('code').value === buy.code && get('price').value === buy.price &&
    get('quantity').value === buy.quantity && get('pickImage').textContent === '选择截图' && requests.length === 0);
  get('openNoteOrder').click();
  assertThat('open current stock without losing order', stockNotes[0] === buy.code && get('price').value === '12.30');
  submit('orderForm');
  assertThat('phone mode explains missing key and history', requests.length === 0 && get('gptReport').hidden &&
    get('analysisStatus').textContent.includes('API Key') && get('analysisStatus').textContent.includes('历史成交记录'));
  get('connect').click();
  assertThat('fresh install defaults to phone route', get('modePhone').checked && !get('phonePanel').hidden);
  assertThat('standard analysis model defaults to mini', get('modelStandard').checked);
  const priorScreenshotRequests = screenshotPrompts;
  get('modelAdvanced').click();
  assertThat('model setting persists without a credential or network request',
    !hasKey && reviewModel === 'gpt-6.2-astra' && requests.length === 0 && screenshotPrompts === priorScreenshotRequests);
  get('modeComputer').click();
  assertThat('selectable computer setup', mode === 'computer' && !get('computerPanel').hidden && get('phonePanel').hidden);
  assertThat('phone screenshot model remains visible on the paired route',
    get('modelAdvanced').checked && get('modelAdvanced').closest('fieldset').getClientRects().length > 0);
  get('modelStandard').click();
  assertThat('can switch back without dispatch', reviewModel === 'gpt-5.4-mini' && requests.length === 0);
  get('rulesBack').click();
  submit('orderForm');
  assertThat('computer mode gates on pairing only', requests.length === 0 && get('analysisStatus').textContent.includes('配对'));
  get('connect').click();
  fill('pairingCode', 'incomplete');
  submit('pairingForm');
  assertThat('bad pairing stays editable', !get('rulesPage').hidden && !get('pairError').hidden);
  fill('pairingCode', 'valid-test-code');
  submit('pairingForm');
  assertThat('saved pairing never submits by itself', requests.length === 0 && !get('orderPage').hidden && get('price').value === '12.30');
  submit('orderForm');
  const first = requests[0];
  assertThat('confirmed order uses paired computer without a phone key', first.mode === 'computer' && first.payload.order.price === '12.30' &&
    first.payload.order.quantity === 100 && first.payload.order.type === '限价' && !get('resultPage').hidden);
  assertThat('only required data leaves phone', Object.keys(first.payload).sort().join() === 'limits,order,plan' &&
    first.payload.plan.entry === '' && !JSON.stringify(first.payload).includes('valid-test-code'));
  assertThat('loading separate from model answer', get('gptReport').hidden && !get('analysisState').hidden);
  get('resultBack').click();
  assertThat('back cancels request', canceled.includes(first.id));
  tradeCheck.analysisDone(first.id, mockResult);
  assertThat('late reply after back ignored', get('gptReport').hidden && !get('orderPage').hidden);
  submit('orderForm');
  const second = requests[1];
  assertThat('fresh request ID per submit', second.id !== first.id);
  const pcNetwork = '电脑连接 OpenAI API 失败，请检查电脑的网络和代理后重试。';
  tradeCheck.analysisFailed(second.id, pcNetwork);
  assertThat('paired provider failure offers manual retry', get('gptReport').hidden && !get('retry').hidden &&
    !get('analysisState').hidden && get('analysisStatus').textContent === pcNetwork && requests.length === 2);
  get('retry').click();
  const third = requests[2];
  assertThat('paired retry keeps the confirmed order', JSON.stringify(third.payload) === JSON.stringify(second.payload));
  tradeCheck.analysisDone(second.id, mockResult);
  assertThat('retried response cannot overtake a newer request', get('gptReport').hidden);
  tradeCheck.analysisDone(third.id, mockResult);
  assertThat('model content and data provenance displayed', !get('gptReport').hidden &&
    get('analysisMeta').textContent.includes('匹配到 1 条计划') && get('analysisMeta').textContent.includes('3 笔') &&
    get('analysisMeta').textContent.includes('股票笔记手工记录') &&
    get('analysisMeta').textContent.includes('16:02:00') && get('analysisSections').textContent.includes('测试行情'));
  const legacyQuantity = get('gptReport').querySelector('.decision-quantity');
  assertThat('paired legacy response has no inferred trade size or technical passes',
    !get('orderTradePoint') && (!legacyQuantity || !/[0-9]+\s*股/.test(legacyQuantity.textContent)) &&
    !reportCheck(/收益风险比/,'pass') && !reportCheck(/成交量/,'pass') &&
    !get('reportChecks').textContent.includes('2.85'));
  assertThat('manual orders use the submitted limit and quantity; legacy reports keep execution unknown',
    get('portfolioWhatIf').textContent.includes('1,230 元') && get('portfolioWhatIf').textContent.includes('可执行股数待核对') &&
    !get('whatIfSector').value && !get('whatIfResults').querySelector('.whatif-row'));
  get('openNoteResult').click();
  assertThat('stock note can be opened from completed analysis', stockNotes[1] === buy.code);
  share({code: '000001', side: '卖出', price: '', quantity: '80'});
  assertThat('old advice cleared on new share', get('analysisSummary').textContent === '' && get('gptReport').hidden);
  submit('orderForm');
  assertThat('missing limit price blocks request', requests.length === 3 && !get('orderError').hidden);
  get('market').click();
  document.querySelector('input[value="risk"]').click();
  submit('orderForm');
  const fourth = requests[3];
  assertThat('market sell payload', fourth.payload.order.type === '市价' && fourth.payload.order.price === null &&
    fourth.payload.plan.sellReason === '主动降低风险' && fourth.payload.plan.entry === '' && fourth.payload.order.code === '000001');
  tradeCheck.newShare();
  tradeCheck.analysisFailed(fourth.id, 'stale');
  assertThat('new share cancels and hides stale error', canceled.includes(fourth.id) && get('analysisStatus').textContent === '');
  tradeCheck.shareFailed(false);
  assertThat('failed OCR allows editing', !get('orderFields').disabled && get('showImage').hidden);
  share(buy); submit('orderForm');
  const fifth = requests[4];
  fill('quantity', '300');
  tradeCheck.analysisDone(fifth.id, mockResult);
  assertThat('edits invalidate in-flight result', canceled.includes(fifth.id) && get('gptReport').hidden);
  submit('orderForm');
  tradeCheck.analysisDone(requests[5].id, {advice: {summary: 'invalid'}});
  assertThat('malformed success treated as failure', !get('retry').hidden && get('gptReport').hidden);
  get('finish').click();
  assertThat('finish clears order and model content', get('code').value === '' && get('analysisSummary').textContent === '');
  share(buy);
  get('openRules').click();
  assertThat('paired computer choice restored', get('modeComputer').checked);
  get('modePhone').click();
  get('importHistory').click();
  historyStatus = '已导入股票笔记，尚无有效成交。';
  tradeCheck.settingsChanged();
  assertThat('picker works before entering a key and surfaces actual import state',
    deviceActions.includes('file picker') && get('historyState').textContent === historyStatus);
  get('setKey').click();
  hasKey = true;
  tradeCheck.settingsChanged();
  assertThat('key uses native dialog, UI shows only saved status', deviceActions.includes('key dialog') &&
    get('keyState').textContent.includes('已保存') && !get('removeKey').hidden);
  get('phoneDone').click();
  submit('orderForm');
  assertThat('notes-only phone import cannot produce history-based advice', requests.length === 6 &&
    get('analysisStatus').textContent.includes('导入历史成交记录') && !get('analysisStatus').textContent.includes('API Key'));
  get('connect').click();
  get('importHistory').click();
  hasHistory = true;
  historyStatus = '券商文件已导入，也已导入股票笔记。';
  tradeCheck.settingsChanged();
  get('phoneDone').click();
  assertThat('returning from import preserves order and costs no request', requests.length === 6 && get('code').value === buy.code &&
    get('dataNote').textContent.includes('腾讯') && get('dataNote').textContent.includes('OpenAI'));
  paired = false;
  submit('orderForm');
  const phoneRequest = requests[6];
  assertThat('phone request needs no paired computer', phoneRequest.mode === 'phone' && get('analysisStatus').textContent.includes('手机'));
  const denied = 'OpenAI 拒绝了此 API Key，请在手机上更新密钥。';
  tradeCheck.analysisFailed(phoneRequest.id, denied);
  assertThat('mobile authentication failure keeps the precise reason and offers retry',
    get('analysisStatus').textContent === denied && !get('retry').hidden && get('gptReport').hidden);
  get('retry').click();
  const retriedPhone = requests[7];
  assertThat('mobile retry keeps the order and uses only one fresh request', requests.length === 8 &&
    JSON.stringify(retriedPhone.payload) === JSON.stringify(phoneRequest.payload) && retriedPhone.id !== phoneRequest.id);
  const manualPoint = {code:retriedPhone.payload.order.code,side:retriedPhone.payload.order.side,
    state:'watch',headline:'手工委托等待趋势确认',trigger:'三层趋势尚未对齐。'};
  tradeCheck.analysisDone(retriedPhone.id,{...mockResult,meta:{...mockResult.meta,tradePoint:manualPoint}});
  assertThat('manual phone report presents a matching local point through the confirmed order',
    !get('gptReport').hidden && get('orderTradePoint').textContent.includes(manualPoint.headline));
  get('resultBack').click();
  submit('orderForm');
  const lastPhone = requests[8];
  tradeCheck.settingsChanged();
  tradeCheck.analysisDone(lastPhone.id, mockResult);
  assertThat('changed mobile settings invalidate outstanding request', canceled.includes(lastPhone.id) &&
    get('gptReport').hidden && get('analysisStatus').textContent.includes('重新核对'));
  get('connect').click();
  get('removeKey').click();
  get('removeHistory').click();
  assertThat('clearing key and history uses native confirmation actions', deviceActions.includes('remove key dialog') &&
    deviceActions.includes('clear history dialog'));
  hasKey = false;
  hasHistory = false;
  historyStatus = '尚未导入成交记录。';
  tradeCheck.settingsChanged();
  get('phoneDone').click();
  assertThat('removal preserves shared order and screenshot action', !screenshotAction.hidden && get('code').value === buy.code);
  assertThat('no order, pairing code or model content in WebView storage', localStorage.length === 0);
  const previousRequests = requests.length, previousImages = screenshotPrompts;
  get('tabJournal').click();
  assertThat('empty journal distinguishes unmeasurable results and empty advice', !get('journalPage').hidden &&
    get('tabJournal').getAttribute('aria-current') === 'page' &&
    get('journalProfit').textContent.includes('尚无可核算') && get('journalRows').children.length === 0);
  performance = {sellFills:3, coveredFills:2, netYuan:-18.50};
  decisions = [3,2].map(id => ({id, code:'000001', side:'卖出', price:10, quantity:200, at:'2026-09-01T07:00:00Z',
    orderAlternatives:{targetCode:id===3?'000001':'600000',status:'peers',asOf:'2026-08-31',rows:[
      {code:'600010',name:'示例同行',entryEligible:false,nextCheck:'复核该股自己的量能和买点。'}]},
    tradePoint:{code:id===3?'000001':'600000',side:'卖出',state:'watch',headline:'当时退出待核',price:'当时快照 10.01 元',
      trigger:id===3?'核对原退出计划。':'不应串入的股票'},
    title:'先调整卖出股数', execution:'待核对', summary:'拟卖超过可卖', strategy, actions:['核对股数'], market:'收盘价 10 元',
    screenerSummary:'生成报告时的量价证据', orderVsQuote:{description:'限价与卖一同价，可能排队。'}}));
  get('tabOrder').click(); get('tabJournal').click();
  function expandFirstRecord() {
    const first = get('journalRows').firstElementChild;
    first.open = true;
    first.dispatchEvent(new Event('toggle'));
  }
  assertThat('closed records defer their evidence and controls', !get('journalRows').querySelector('select'));
  expandFirstRecord();
  assertThat('original order book remains a historical observation in the journal',
    get('journalRows').textContent.includes('委托时盘口') && get('journalRows').textContent.includes('可能排队') &&
    get('journalRows').textContent.includes('当时的卖点判断 · 回顾') && get('journalRows').textContent.includes('当时快照 10.01 元'));
  assertThat('journal keeps the initial alternative as a dated observation',
    get('journalRows').textContent.includes('示例同行 600010 · 当时仅观察') && get('journalRows').textContent.includes('当时复核条件　复核该股自己的量能和买点。'));
  assertThat('covered net P&L has scope and evidence', get('journalProfit').textContent.includes('-18.50') &&
    get('journalProfit').textContent.includes('共 3 笔卖出') && get('journalProfit').textContent.includes('2 笔有含费依据'));
  const select = get('journalRows').querySelector('select');
  select.value = '部分成交'; select.dispatchEvent(new Event('change'));
  get('journalMore').click();
  const olderCard = get('journalRows').lastElementChild;
  olderCard.open = true;
  olderCard.dispatchEvent(new Event('toggle'));
  assertThat('journals page through and can mark partial execution', get('journalRows').children.length === 2 &&
    get('journalMore').hidden && get('journalRows').textContent.includes('收盘价 10 元') &&
    !olderCard.textContent.includes('不应串入的股票') && !olderCard.textContent.includes('当时的卖点判断 · 回顾') &&
    !olderCard.textContent.includes('首次分析时的备选') &&
    get('journalRows').textContent.includes('生成报告时的量价证据') &&
    get('journalRows').querySelector('.trade-strategy').textContent.includes(strategy.invalidation) &&
    get('journalCoachCard').textContent.includes('逆纪律') &&
    get('journalCoachCard').textContent.includes('心态 ·') &&
    get('journalCoachCard').textContent.includes('知行合一') &&
    get('journalCoachCard').textContent.includes('单笔期望') &&
    get('headerContext').textContent === '交易复盘' &&
    document.querySelectorAll('#appTabBar svg.tab-icon').length === 4 &&
    Boolean(get('journalRows').querySelector('.journal-exec-bar')) &&
    get('orderTitle').classList.contains('sr-only') && get('journalTitle').classList.contains('sr-only'));
  const originalDecisions = decisions;
  decisions = [{...originalDecisions[0], execution:'已成交', quantity:1000,
    strategy:{decision:'可按条件减仓', shares:100, sellReady:true}}];
  get('tabOrder').click(); get('tabJournal').click();
  expandFirstRecord();
  const receiptRow = get('journalRows').firstElementChild;
  const receiptCount = receiptRow.querySelector('input');
  const receiptTiming = receiptRow.querySelectorAll('select')[1];
  const saveReceipt = Array.from(receiptRow.querySelectorAll('button')).find(button => button.textContent === '保存成交核对');
  assertThat('a legacy fill is unverified and does not inherit the order quantity',
    receiptCount.value === '' && get('journalCoachBadge').textContent !== '纪律良好' &&
    get('journalCoachCard').textContent.includes('股数、建议或有效时机待核') &&
    !get('journalCoachCard').textContent.includes('知行合一 100%'));
  receiptCount.value = '1000'; saveReceipt.click();
  assertThat('oversized receipt is counted even when timing unknown', get('journalCoachCard').textContent.includes('超过当时建议上限') &&
    get('journalCoachCard').textContent.includes('知行合一 0% · 已核 1 笔'));
  receiptCount.value = '100'; receiptTiming.value = 'confirmed'; saveReceipt.click();
  assertThat('confirmed timing and exact cap are accepted', get('journalCoachCard').textContent.includes('知行合一 100% · 已核 1 笔'));
  receiptTiming.value = 'miss'; saveReceipt.click();
  assertThat('quantity confirmation alone cannot overcome invalid timing', get('journalCoachCard').textContent.includes('原建议有效时机以外成交'));
  decisions = originalDecisions;
  Date.now = () => Date.parse('2026-09-15T04:00:00Z');
  get('journalPeriodTabs').querySelector('[data-period="day"]').click();
  assertThat('day filter shows only day titles, coach and empty state without annual clutter', !get('journalPeriodNav').hidden &&
    get('journalCoachTitle').textContent.includes('今日操作分析') &&
    get('journalProfitTitle').textContent === '今日已实现净盈亏' &&
    get('journalListHeading').textContent === '今日委托记录' &&
    get('journalRows').children.length === 0 && get('journalMessage').textContent.includes('暂无'));
  get('journalPeriodTabs').querySelector('[data-period="month"]').click();
  assertThat('month filter matches September 2026 decisions and updates KPIs', get('journalRows').children.length === 2 &&
    get('journalRangeLabel').textContent.includes('2026 年 9 月') &&
    get('journalPeriodStats').textContent.includes('2 笔'));
  get('journalPrevPeriod').click();
  assertThat('stepping back to August 2026 clears September items and reveals reset', get('journalRows').children.length === 0 &&
    !get('journalResetPeriod').hidden && get('journalRangeLabel').textContent.includes('2026 年 8 月'));
  get('journalPeriodTabs').querySelector('[data-period="week"]').click();
  assertThat('week filter shows Monday-to-Sunday range', !get('journalPeriodNav').hidden &&
    get('journalRangeLabel').textContent.includes('至'));
  Date.now = originalNow;
  get('tabOrder').click(); get('tabJournal').click();
  expandFirstRecord();
  assertThat('reopening retains execution, resets to all, with no API call', get('journalRows').querySelector('select').value === '部分成交' &&
    requests.length === previousRequests && screenshotPrompts === previousImages);
  const journalCalls = [];
  window.AndroidHost.requestJournalPage = (mode, from, to, label, before, requestId) =>
    journalCalls.push({mode, before, requestId});
  get('tabOrder').click(); get('tabJournal').click();
  const journalAll = journalCalls.at(-1);
  assertThat('journal publishes loading state before native I/O completes',
    !get('journalPage').hidden && get('journalProfit').textContent.includes('正在读取') &&
    get('journalCoachCard').hidden && get('journalRows').children.length === 0 && journalAll.mode === 'all');
  const weekTab = get('journalPeriodTabs').querySelector('[data-period="week"]');
  weekTab.click(); weekTab.click(); get('tabJournal').click();
  const journalWeek = journalCalls.at(-1);
  const dataset = {overview:performance, page:{items:decisions.slice(0,1),more:true}, account:{active:false}};
  tradeCheck.journalPageResult(journalAll.requestId, dataset, '');
  assertThat('repeat taps collapse and an older range cannot replace loading data',
    journalCalls.length === 2 && journalWeek.mode === 'week' && get('journalRows').children.length === 0);
  tradeCheck.journalPageResult(journalWeek.requestId, dataset, '');
  const journalAiCalls = [];
  hasKey = true;
  window.AndroidHost.reviewJournalAi = (...args) => journalAiCalls.push(args);
  get('journalAiBtn').click();
  assertThat('AI review gives immediate feedback and submits only once', get('journalAiBtn').disabled &&
    !get('journalAiStatus').hidden && journalAiCalls.length === 1);
  get('journalMore').click(); get('journalMore').click();
  const journalMore = journalCalls.at(-1);
  assertThat('only one request for the next page is allowed',
    journalMore.before === decisions[0].id && journalCalls.length === 3 && get('journalMore').disabled);
  tradeCheck.journalPageResult(journalMore.requestId, null, '读取失败');
  assertThat('failed pagination keeps the current page and exposes retry',
    get('journalRows').children.length === 1 && !get('journalMore').disabled && get('journalMore').textContent === '重新读取');
  get('journalMore').click();
  const pendingMore = journalCalls.at(-1);
  get('tabOrder').click();
  tradeCheck.journalPageResult(pendingMore.requestId, {page:{items:decisions.slice(1),more:false}}, '');
  assertThat('late pagination after leaving cannot add rows', get('journalRows').children.length === 1);
  get('tabJournal').click();
  const fullPage = Array.from({length:15}, (_, index) => ({...decisions[0],id:1000-index}));
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, {...dataset,
    page:{items:fullPage,more:false}, overview:{...performance,trades:Array(60).fill({code:'000001',side:'买入',qty:100,price:10})}}, '');
  assertThat('full journal page builds only its fifteen headings and defers the sixty fills',
    get('journalRows').querySelectorAll('*').length === 45 && !get('journalTradesWrap').querySelector('.period-trade-row'));
  const tradeDetails = get('journalTradesWrap').querySelector('details');
  tradeDetails.open = true; tradeDetails.dispatchEvent(new Event('toggle'));
  assertThat('expanding trade details materializes the complete set once', get('journalTradesWrap').querySelectorAll('.period-trade-row').length === 60);
  assertThat('returning while GPT works retains the pending review', get('journalAiBtn').disabled && !get('journalAiStatus').hidden);
  tradeCheck.journalCoachAiResult(journalAiCalls[0].at(-1), {headline:'周复盘完成',diagnosis:'周测试'}, '');
  assertThat('the old period AI result stays out of the current period', !get('journalAiBtn').disabled && get('journalAiResult').hidden);
  weekTab.click();
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, dataset, '');
  assertThat('returning to original period shows the completed AI review', !get('journalAiResult').hidden &&
    get('journalAiResult').textContent.includes('周复盘完成') && journalAiCalls.length === 1);
  const savedTimer = window.setTimeout, stateReads = [];
  let stateTimer;
  window.setTimeout = (fn, ms, ...args) => {
    if (ms === 75) { stateTimer = fn; return 123456; }
    return savedTimer(fn, ms, ...args);
  };
  window.AndroidHost.requestLedgerReviewState = id => stateReads.push(id);
  try {
    tradeCheck.tzzbChanged(); tradeCheck.tzzbChanged(); stateTimer();
    tradeCheck.tzzbChanged(); tradeCheck.tzzbChanged();
    assertThat('progress messages keep at most one ledger report read in flight', stateReads.length === 1);
    tradeCheck.ledgerReviewStateResult(stateReads[0], {active:false}, '');
    stateTimer();
    assertThat('progress during a read coalesces to one final refresh', stateReads.length === 2);
    get('tabOrder').click();
    tradeCheck.ledgerReviewStateResult(stateReads[1], {active:true, label:'离页后的旧账本'}, '');
    assertThat('leaving the journal discards prior account callbacks', get('accountReview').hidden);
  } finally {
    window.setTimeout = savedTimer;
    delete window.AndroidHost.requestLedgerReviewState;
  }
  const detailReads = [], detailCancels = [];
  window.AndroidHost.requestJournalTrades = (from, to, offset, id) => detailReads.push({from,to,offset,id});
  window.AndroidHost.cancelJournalTrades = id => detailCancels.push(id);
  Date.now = () => Date.parse('2026-12-02T06:00:00Z');
  get('tabJournal').click();
  const dayTab = get('journalPeriodTabs').querySelector('[data-period="day"]');
  dayTab.click();
  const daySummary = {total:2,buyCount:1,sellCount:1,executedCount:1,pendingCount:1,skippedCount:0};
  const coverage = {kind:'tzzb',label:'测试普通股票账户',lastFlowDay:'2026-12-01',queriedTo:'2026-12-02',
    rangeState:'awaitingFlows',flowCount:0};
  const snapshot = {overview:{activity:{buyFills:0,sellFills:0,buyYuan:0,sellYuan:0},coverage},
    page:{items:[decisions[0]],more:true,summary:daySummary},account:{active:false}};
  const metric = kind => get('journalPeriodStats').querySelector('[data-metric=' + kind + ']');
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, snapshot, '');
  assertThat('today identifies a pending ledger without reporting zero confirmed trades',
    get('journalPeriodStats').firstElementChild === metric('fills') && metric('fills').textContent.includes('尚无当日流水') &&
    !metric('fills').textContent.includes('0 笔') && metric('advice').textContent.includes('本机核对 2 笔') &&
    get('journalCoverage').textContent.includes('测试普通股票账户') && get('journalCoverage').textContent.includes('最近实际流水 2026-12-01') &&
    get('journalCoverage').textContent.includes('已查询至 2026-12-02'));
  const pendingOnly = {...snapshot, page:{items:[decisions[1]], more:false, summary:{total:1,buyCount:0,sellCount:1,executedCount:0,pendingCount:1,skippedCount:0}}};
  dayTab.click(); get('journalPrevPeriod').click(); dayTab.click();
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, pendingOnly, '');
  assertThat('incomplete period without judged executions renders neutral coach badge instead of pass green',
    get('journalCoachBadge').textContent === '待核实' && get('journalCoachBadge').classList.contains('coach-neutral'));
  get('journalPrevPeriod').click();
  const counts = {buyFills:28,sellFills:4,buyYuan:1234,sellYuan:456};
  const complete = {...snapshot,overview:{activity:counts,coverage:{...coverage,rangeState:'covered',flowCount:35,repoFlows:2,dividendFlows:1}}};
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, complete, '');
  assertThat('real fills and other flows have separate totals', metric('fills').textContent.includes('32 笔') &&
    metric('fills').textContent.includes('买入 28 笔 · 卖出 4 笔') && get('journalCoverage').textContent.includes('原始流水 35 条') &&
    get('journalCoverage').textContent.includes('回购相关 2 条') && get('journalCoverage').textContent.includes('派息 1 条'));
  metric('advice').click();
  assertThat('advice opens local intent records', get('journalDetailRows').textContent.includes('拟委托') && !detailReads.length);
  get('journalDetailNext').click();
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, {page:{items:[{...decisions[1],code:'600099',execution:'未成交'}],more:false}}, '');
  assertThat('next advice page reflects an actual next record', get('journalDetailRows').textContent.includes('600099') &&
    get('journalDetailRows').textContent.includes('未成交') && get('journalDetailNext').hidden);
  metric('execution').click();
  assertThat('execution uses the saved manual status', get('journalDetailRows').textContent.includes('手动标记 部分成交') && !detailReads.length);
  metric('fills').click();
  const read = () => detailReads.at(-1);
  const fillPage = {items:[{date:'2026-12-01',time:'10:28:00',code:'600199',name:'测试成交',side:'买入',
    qty:100,price:3.1,amountYuan:310}],more:true,nextOffset:1,total:32,generation:7};
  tradeCheck.journalTradesResult(read().id,fillPage,'');
  assertThat('actual trades open only for the selected Shanghai date', read().from === '2026-12-01' && read().to === read().from &&
    read().offset === 0 && get('journalDetailRows').textContent.includes('测试成交') && get('journalDetailRows').textContent.includes('100 股 × 3.1 元'));
  get('journalDetailNext').click();
  assertThat('fill paging uses the returned offset', read().offset === 1);
  tradeCheck.journalTradesResult(read().id,null,'暂时不可用');
  assertThat('failed detail read can retry the same page', get('journalDetailNext').textContent === '重试');
  get('journalDetailNext').click();
  tradeCheck.journalTradesResult(read().id,{...fillPage,items:[{...fillPage.items[0],code:'600299'}],more:false},'');
  assertThat('last fill page and previous control', get('journalDetailRows').textContent.includes('600299') &&
    get('journalDetailNext').hidden && !get('journalDetailPrev').hidden && read().offset === 1);
  metric('money').click();
  tradeCheck.journalTradesResult(read().id,fillPage,'');
  assertThat('amount detail provides one currency amount per fill', get('journalDetailRows').textContent.includes('成交额 310.00 元'));
  get('journalDetailNext').click();
  tradeCheck.journalTradesResult(read().id,{...fillPage,more:false,generation:8},'');
  assertThat('a different snapshot generation invalidates both rows and KPIs', get('journalMetricDetail').hidden && get('journalPeriodStats').hidden);
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, complete, '');
  metric('fills').click();
  const staleId = read().id;
  weekTab.click();
  tradeCheck.journalTradesResult(staleId,fillPage,'');
  assertThat('switching period cancels and discards late trade detail', detailCancels.includes(staleId) &&
    get('journalMetricDetail').hidden && !get('journalDetailRows').textContent);
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, complete, '');
  metric('fills').click();
  const oldAccountRead = read().id;
  tradeCheck.ledgerUpdated();
  tradeCheck.journalTradesResult(oldAccountRead,fillPage,'');
  assertThat('source changes invalidate the detail and never call GPT', detailCancels.includes(oldAccountRead) && get('journalMetricDetail').hidden &&
    requests.length === previousRequests && screenshotPrompts === previousImages && journalAiCalls.length === 1);
  get('journalPeriodTabs').querySelector('[data-period="month"]').click();
  const monthly = {...complete,overview:{...complete.overview,coverage:{kind:'broker',label:'券商交割单',rangeState:'unknown'}}};
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, monthly, '');
  metric('money').click();
  assertThat('month queries the calendar range and identifies the actual imported source',
    read().from === '2026-12-01' && read().to === '2026-12-31' && get('journalCoverage').textContent.includes('券商交割单') &&
    !get('journalCoverage').textContent.includes('最近实际流水'));
  get('journalPeriodTabs').querySelector('[data-period="all"]').click();
  tradeCheck.journalPageResult(journalCalls.at(-1).requestId, monthly, '');
  metric('fills').click();
  assertThat('full history requests both unbounded dates', read().from === '' && read().to === '');
  const beforeLeaving = read().id;
  get('tabOrder').click();
  tradeCheck.journalTradesResult(beforeLeaving,fillPage,'');
  assertThat('leaving the journal cancels detail reads', detailCancels.includes(beforeLeaving) && get('journalMetricDetail').hidden);
  Date.now = originalNow;
  delete window.AndroidHost.requestJournalTrades;
  delete window.AndroidHost.cancelJournalTrades;
  delete window.AndroidHost.reviewJournalAi;
  hasKey = false;
  delete window.AndroidHost.requestJournalPage;
  get('tabOrder').click(); get('openRules').click();
  assertThat('secondary settings page hides bottom tabbar', get('appTabBar').hidden);
  fill('lossBudget', '125.001');
  submit('rulesForm');
  assertThat('invalid fractions cannot save', !get('rulesError').hidden && localStorage.length === 0);
  fill('lossBudget', '125.25');
  fill('positionLimit', '.5');
  submit('rulesForm');
  assertThat('only personal defaults persist and normalize leading-dot decimals', localStorage.length === 1 &&
    JSON.parse(localStorage.getItem('trade-check.personal-rules.v1')).lossBudget === '125.25' &&
    JSON.parse(localStorage.getItem('trade-check.personal-rules.v1')).position === '0.5');
  get('openRules').click();
  assertThat('saved budgets reappear without requiring a fee reserve', get('lossBudget').value === '125.25' &&
    !get('lossCostReserve') && get('positionLimit').value === '0.5' && get('extraRules').open);
  hasKey = true; tradeCheck.settingsChanged(); get('phoneDone').click();
  tradeCheck.newShare(true); screenshotAction.click();
  assertThat('saved budgets travel with next screenshot', screenshotPrompts === previousImages + 1);
  hasHistory = true;
  paired = true;
  for (mode of ['phone','computer']) {
    share(buy);
    let onTimeout;
    const setTimer = window.setTimeout;
    window.setTimeout = (callback, delay, ...args) => {
      if (delay === 180000) onTimeout = callback;
      return setTimer.call(window, callback, delay, ...args);
    };
    try { submit('orderForm'); } finally { window.setTimeout = setTimer; }
    const waiting = requests[requests.length-1];
    assertThat('manual review armed its watchdog', typeof onTimeout === 'function' && waiting.mode === mode);
    onTimeout();
    assertThat('watchdog reports which device to check and releases manual retry', canceled.includes(waiting.id) &&
      !get('retry').hidden && get('analysisStatus').textContent.includes('代理') &&
      get('analysisStatus').textContent.includes(mode === 'phone' ? '手机网络' : '电脑代理'));
    tradeCheck.analysisDone(waiting.id, mockResult);
    assertThat('a late report cannot overwrite a timed-out request', get('gptReport').hidden);
  }
}

async function guideChecks() {
  const get = id => document.getElementById(id);
  const check = (condition, message) => { if (!condition) throw new Error('guide: ' + message); };
  const search = text => {
    get('guideSearch').value = text;
    get('guideSearch').dispatchEvent(new Event('input'));
  };
  tradeCheck.newShare(false);
  get('openRules').click();
  get('lossBudget').value = '237.50';
  check(!document.querySelector('script[src^="guide-"]'), 'guide data loaded on startup');
  get('openGuide').click();
  const loaded = window.TradeGuide.open();
  check(tradeCheck.handleBack(), 'system back');
  await loaded;
  check(!get('rulesPage').hidden && get('guidePage').hidden, 'late load displaced settings');
  check(get('lossBudget').value === '237.50', 'draft setting lost');
  get('openGuide').click();
  check(get('headerContext').textContent === '规则手册', 'guide header context');
  const entries = get('guideEntries');
  check(entries.querySelectorAll('details').length === window.TradeGuideFormulas.length, 'default category');
  entries.querySelector('summary').click();
  check(entries.querySelector('details').open, 'explanation did not expand');
  get('guideTabs').querySelector('[data-guide=indicators]').click();
  check(entries.querySelectorAll('details').length === window.TradeGuideIndicators.length, 'indicator category');
  search('ＭＡＣＤ');
  check(entries.textContent.includes('MACD') && entries.querySelector('h2').textContent === '选股公式', 'cross-category search');
  search('qzx0000000');
  check(!entries.childElementCount && get('guideStatus').textContent.includes('没有匹配'), 'empty result');
  get('guideTabs').querySelector('[data-guide=trading]').click();
  check(!get('guideSearch').value && entries.querySelectorAll('details').length === window.TradeGuideTrading.length,
    'switch category after search');
  const sourcesRead = [];
  window.AndroidHost.openGuideSource = key => sourcesRead.push(key);
  get('guideTabs').querySelector('[data-guide=software]').click();
  check(entries.textContent.includes('盈透') && entries.textContent.includes('同花顺'), 'software references');
  search('IBKR');
  check(entries.querySelectorAll('details').length === 1 && entries.textContent.includes('假设持仓'), 'find IBKR');
  entries.querySelector('summary').click();
  entries.querySelector('.guide-sources button').click();
  check(sourcesRead.join() === 'ibkr', 'open the matching official source');
  delete window.AndroidHost.openGuideSource;
  get('guideBack').click();
  check(!get('rulesPage').hidden && document.activeElement === get('openGuide'), 'return to settings');
  check(document.querySelectorAll('script[src^="guide-"]').length === 4, 'duplicate asset reads');
  check(tradeCheck.handleBack() && !get('orderPage').hidden, 'back to order');
}

function exposureChecks() {
  const el = document.getElementById('exposureAttributionCard');
  const calls = [];
  const view = window.ExposureAttribution;
  window.AndroidHost.requestExposureAttribution = (from,to,refresh,id) => calls.push({from,to,refresh,id});
  view.open('2026-11-01','2026-11-30');
  const read = calls.at(-1);
  if (read.refresh || read.to !== '2026-11-30') throw Error('Account view must read the chosen period first');
  view.receive(read.id,{state:'ready',total:2,identified:1,ambiguousLegacy:1,missingLegacy:0});
  if (!el.textContent.includes('多组匹配 1 轮')) throw Error('Unmatched legacy trades disappeared');
  el.querySelector('button').click();
  const calc = calls.at(-1);
  if (!calc.refresh) throw Error('Calculate button did not request quotes');
  view.receive(calc.id,{state:'ready',total:2,identified:1,covered:1,gross:-5,
    market:10,industry:-8,stock:-10,execution:3,adjustment:0,ambiguousLegacy:1,missingLegacy:0});
  if (!el.textContent.includes('已核算 1 / 2 轮') || !el.textContent.includes('拖累最大的是个股相对同行') ||
      el.querySelectorAll('tr').length !== 5) throw Error('Account decomposition and coverage are incomplete');
  view.reset();
  view.receive(calc.id,{state:'ready',total:0});
  if (!el.hidden) throw Error('Stale attribution replaced current account');
  delete window.AndroidHost.requestExposureAttribution;
}

async function main() {
  const assets = path.resolve(__dirname, '../app/src/main/assets');
  const html = fs.readFileSync(path.join(assets, 'index.html'), 'utf8')
    .replace('</body>', '<script src="checks.js"></script></body>');
  const checks = 'window.addEventListener("load", async function () { try { (' + browserChecks + ')(); await (' + guideChecks + ')(); (' + exposureChecks + ')(); document.title = "UI_CHECKS_OK"; } ' +
    'catch (error) { document.title = "UI_CHECKS_FAILED " + error.message; } });';
  const routes = {
    '/': ['text/html', html],
    '/review.js': ['text/javascript', fs.readFileSync(path.join(assets, 'review.js'))],
    '/portfolio-whatif.js': ['text/javascript', fs.readFileSync(path.join(assets, 'portfolio-whatif.js'))],
    '/tzzb.js': ['text/javascript', fs.readFileSync(path.join(assets, 'tzzb.js'))],
    '/account-review.js': ['text/javascript', fs.readFileSync(path.join(assets, 'account-review.js'))],
    '/exposure-attribution.js': ['text/javascript', fs.readFileSync(path.join(assets, 'exposure-attribution.js'))],
    '/screenshot-outcomes.js': ['text/javascript', fs.readFileSync(path.join(assets, 'screenshot-outcomes.js'))],
    '/order-market-metrics.js': ['text/javascript', fs.readFileSync(path.join(assets, 'order-market-metrics.js'))],
    '/pick-pool.js': ['text/javascript', fs.readFileSync(path.join(assets, 'pick-pool.js'))],
    '/pick-discovery.js': ['text/javascript', fs.readFileSync(path.join(assets, 'pick-discovery.js'))],
    '/report-checks.js': ['text/javascript', fs.readFileSync(path.join(assets, 'report-checks.js'))],
    '/monthly-lookup.js': ['text/javascript', fs.readFileSync(path.join(assets, 'monthly-lookup.js'))],
    '/review.css': ['text/css', fs.readFileSync(path.join(assets, 'review.css'))],
    '/brand-mark.png': ['image/png', fs.readFileSync(path.join(assets, 'brand-mark.png'))],
    '/checks.js': ['text/javascript', checks]
  };
  for (const file of ['guide.js', 'guide-formulas.js', 'guide-indicators.js', 'guide-trading.js', 'guide-software.js']) {
    routes['/' + file] = ['text/javascript', fs.readFileSync(path.join(assets, file))];
  }
  const server = http.createServer((request, response) => {
    const route = Object.hasOwn(routes, request.url) && routes[request.url];
    if (!route) { response.writeHead(404).end(); return; }
    response.writeHead(200, {'Content-Type': route[0] + '; charset=utf-8'}).end(route[1]);
  });
  const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'trade-ui-test-'));
  try {
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const chrome = process.env.CHROME_BIN || (process.platform === 'win32'
      ? path.join(process.env.ProgramFiles, 'Google/Chrome/Application/chrome.exe') : 'google-chrome');
    const {stdout} = await promisify(execFile)(chrome, ['--headless', '--disable-gpu', '--no-first-run', '--dump-dom', '--virtual-time-budget=1000',
      '--disable-background-networking', '--user-data-dir=' + profile, 'http://127.0.0.1:' + server.address().port],
      {timeout: 30000, maxBuffer: 4 * 1024 * 1024, windowsHide: true});
    const title = stdout.match(/<title>([^<]*)<\/title>/);
    assert.equal(title && title[1], 'UI_CHECKS_OK');
    console.log('Android sharing, screenshot advice, pairing, manual review and offline settings guide UI checks passed.');
  } finally {
    server.close();
    if (path.dirname(profile) === path.resolve(os.tmpdir()) && path.basename(profile).startsWith('trade-ui-test-')) {
      fs.rmSync(profile, {recursive: true, force: true, maxRetries: 3, retryDelay: 150});
    }
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
