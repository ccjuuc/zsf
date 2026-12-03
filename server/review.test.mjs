import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { mkdtemp, rm, writeFile, utimes } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { createReviewHandler, callGPT, parseReview } from './review.mjs';
import { getMarketContext } from './context.mjs';

const token = 'test-phone-pairing';
const apiKey = 'test-model-credential';
const order = { code:'600000', side:'买入', type:'限价', price:'12.30', quantity:100 };
const advice = {
  summary:'核对入场价格。', history:'样本只覆盖导出的成交。', market:'以标注的行情时点为准。',
  actions:['检查原定入场条件'], limitations:['测试数据，未包含全部费用'],
};
const fakeModel = 'test-model-snapshot';
const history = { tradeCount:1, coverageStart:'2026-11-10', coverageEnd:'2026-11-10' };
const market = {
  code:order.code, asOf:'2026-11-24T10:00:00+08:00', ageMinutes:0, requiresFreshQuote:true,
  usableForCurrentMarket:true, usableForReview:true, source:'测试报价', freshness:'盘中快照',
};

function modelReply(message = {type:'output_text', text:JSON.stringify(advice)}, status = 'completed') {
  return Response.json({status, model:fakeModel, output:[
    {type:'reasoning', summary:[]},
    {type:'message', role:'assistant', status, content:[message]},
  ]});
}

async function serve(t, options = {}) {
  const handler = createReviewHandler({
    token, apiKey, model:'test-requested-model', historyDirectory:'unused-test-directory',
    historyFor:async () => history, marketFor:async () => market,
    notesFor:async () => ({status:'未提供股票笔记。'}),
    // Fail closed during tests. Nothing can accidentally use the real OpenAI endpoint.
    ask:() => { throw new Error('A test must supply its fake OpenAI transport'); },
    ...options,
  });
  const server = createServer(handler);
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); }));
  return async function post(ticket = {order}, overrides = {}) {
    const {path = '/v1/review', headers, ...rest} = overrides;
    return fetch('http://127.0.0.1:' + server.address().port + path, {
      method:'POST', body:JSON.stringify(ticket),
      headers:{ authorization:'Bearer ' + token, 'content-type':'application/json', ...headers },
      ...rest,
    });
  };
}

function quoteLine(symbol, last, previous, stamp) {
  const fields = Array(32).fill('');
  Object.assign(fields, {1:'Test', 2:symbol.slice(2), 3:last, 4:previous, 30:stamp});
  return 'v_' + symbol + '="' + fields.join('~') + '";';
}

test('paired monthly context matches stock and Shanghai vintage, trims both signs, and never blocks exits', async t => {
  t.mock.method(Date, 'now', () => Date.parse('2026-11-01T00:01:00+08:00'));
  const signed = (id, name, r) => ({id, name, r, n:60,marketDownN:33,bothDownN:0});
  const data = {state:'ready', month:'2026-11', start:'2026-08-03', asOf:'2026-10-30', membershipDate:'2026-11-01',
    stockCode:order.code, sectorId:'BK0001', sectorName:'样本行业', own:{r:.7,n:58,stable:true,marketDownN:11,bothDownN:2},
    sectors:[signed('BK1008','行业甲',.55),signed('BK1009','行业乙',.5),signed('BK1010','行业丙',-.47)],
    peers:[signed(order.code,'错误自指',.99),signed('601001','同行甲',-.5),signed('601002','同行乙',.5)],extra:'unused'};
  const observed = [];
  const post = await serve(t, {ask:async ({data:ticket}) => {
    observed.push(ticket.monthlyLinkage);
    return {model:fakeModel,advice};
  }});
  for (const sample of [data,{...data,stockCode:'123456'},{...data,month:'2026-10'},
    {...data,membershipDate:'2026-11-02'},{...data,asOf:'2026-11-01'}]) {
    assert.equal((await post({order:{...order,side:'卖出'}, monthlyLinkage:sample})).status, 200);
  }
  assert.deepEqual(observed[0].sectors.map(s => s.r), [.55,-.47]);
  assert.deepEqual(observed[0].peers.map(s => s.id), ['601002']);
  assert.equal(observed[0].sectors[0].bothDownN, 0);
  assert.equal(observed[0].own.marketDownN, 11);
  assert.equal(observed[0].own.bothDownN, undefined);
  assert.equal(observed[0].extra, undefined);
  for (const item of observed.slice(1)) assert.deepEqual(item, {state:'unavailable'});
});

test('paired independent risk blocks new purchases, including when submitted as a confident buy', async t => {
  const asOf = '2026-11-30T10:30:00+08:00';
  t.mock.method(Date, 'now', () => Date.parse(asOf) + 15000);
  const post = await serve(t);
  const response = await post({order, marketRadar:{state:'risk', asOf, market:'两指数与广度下行', alertable:true}});
  const report = await response.json();
  assert.equal(response.status, 200);
  assert.equal(report.meta.marketRadar.state, 'risk');
  assert.match(report.advice.summary, /新增 0 股/);
  assert.match(report.meta.model, /未调用/);
});

test('old phone radar and lunch signals cannot supply actionable candidates', async t => {
  const asOf = '2026-11-30T11:29:45+08:00';
  t.mock.method(Date, 'now', () => Date.parse(asOf) + 20000);
  const post = await serve(t, {ask:async ({data}) => {
    assert.equal(data.marketRadar.alertable, false);
    return {model:fakeModel, advice};
  }});
  const report = await (await post({order, marketRadar:{state:'rebound', asOf, market:'旧快照', alertable:true}})).json();
  assert.equal(report.meta.marketRadar.state, 'unavailable');
});

test('paired risk/reward and hard activity rule use independent inputs and apply to buys', async t => {
  const stamp = '2026-11-30T10:30:00+08:00';
  t.mock.method(Date,'now',() => Date.parse(stamp) + 1000);
  let asked = 0;
  const post = await serve(t,{marketFor:async () => ({...market,asOf:stamp}), ask:async ({data}) => {
    asked++; assert.equal(data.activityScreen.state, 'pass'); assert.equal(data.orderPayoff.ratio, 2);
    return {model:fakeModel, advice};
  }});
  const activityScreen = {state:'pass',code:order.code,max6Pct:8.0001,max2Pct:5,from6:'2026-05-30',from2:'2026-09-30',
    asOf:'2026-11-27',sessions6:123,expected6:123,sessions2:38,expected2:38,summary:'已通过'};
  const orderPayoff = {code:order.code,available:true,entry:12.3,stop:12,target:12.9,source:'测试',quoteAsOf:stamp,asOf:'2026-11-27',from:'2026-11-02'};
  const sendBuy = async (screen, payoff) => (await post({order,activityScreen:screen,orderPayoff:payoff})).json();
  const pass = await sendBuy(activityScreen,orderPayoff);
  assert.equal(asked,1); assert.equal(pass.meta.orderPayoff.quoteAsOf,stamp); assert.equal(pass.meta.orderPayoff.code,order.code);
  const threshold = {...activityScreen,state:'block',max6Pct:8,summary:'两项均未超过'};
  const block = await sendBuy(threshold,orderPayoff);
  assert.equal(asked,1); assert.match(block.advice.summary,/0 股/); assert.equal(block.meta.activityScreen.state,'block');
  assert.equal((await sendBuy({...threshold,sessions6:122},orderPayoff)).meta.activityScreen.state,'unknown');
  assert.equal((await sendBuy(activityScreen,{...orderPayoff,target:12.89})).meta.orderPayoff.qualified,false);
  assert.equal(asked,1);
});

test('a paired rebound buy requires an exact verified leader and earlier sector from the same live scan', async t => {
  const asOf = '2026-11-30T10:30:00+08:00', at = Date.parse(asOf);
  let now = at + 1000, asked = 0, expireWhileWaiting = false;
  t.mock.method(Date,'now',() => now);
  const post = await serve(t, {marketFor:async () => ({...market,asOf}), ask:async ({data}) => {
    asked++;
    if (data.order.side === '买入') {
      assert.equal(data.marketRadar.stocks[0].code, order.code);
      assert.equal(data.marketRadar.sectors[0].formationSectorPct,-9);
      assert.equal(data.marketRadar.sectors[0].formationBenchmarkPct,2);
      assert.equal(data.marketRadar.sectors[0].prior20Pct,undefined);
      assert.equal(data.marketRadar.sectors[0].observedAmountShare.sharePct,2);
      assert.equal(data.marketRadar.sectors[0].observedAmountShare.totalAmountYuan,undefined);
      assert.deepEqual(data.marketRadar.stocks[0].priorAmount,{asOf:'2026-11-27',ratio:1.25});
      if (expireWhileWaiting) now = at + 30000;
    }
    return {model:fakeModel,advice};
  }});
  const participation = {sectorCode:'BK0001',universe:12,target:12,verified:11,stable:8,sampled:false,verifiedQuartiles:[3,3,3,2],
    stableAmountYuan:710000,totalAmountYuan:1000000,largestAmountYuan:150000,largestStable:true,
    supportAmountPct:71,exLargestAmountPct:100*560000/850000,exLargestStable:7,
    earlyStable:8,earlyStableAmountYuan:700000,earlyTotalAmountYuan:1000000,earlyLargestAmountYuan:200000,earlyLargestStable:true,
    earlySupportAmountPct:70,earlyExLargestAmountPct:62.5,earlyExLargestStable:7,
    asOfMs:at,validUntilMs:at+180000,confirmationAsOfMs:at-60000};
  const group = {code:'BK0001',name:'样本',earlyStabilized:true,stabilizationFrame:'intraday',stabilizedAtMs:at-120000,marketConfirmedAtMs:at,participation,
    observedAmountShare:{amountYuan:2e8,totalAmountYuan:1e10,sharePct:2,rank:4,verifiedIndustries:90,rosterIndustries:100,asOfMinuteMs:at},
    formationFrame:'fromHigh',formationFrom:'2026-11-18',priorThrough:'2026-11-27',formationSectorPct:-9,formationBenchmarkPct:2,prior20Pct:6,benchmarkPrior20Pct:3};
  const leader = {code:order.code,name:'原标的',sectorCode:group.code,leaderQualified:true,volumeRatio:1.4,payoff:{ratio:2.2},leaderEvidence:{
    received:10,sampleSize:9,dayRank:2,fiveDayRank:1,amountRank:3,
    turnoverState:'ranked',turnoverPct:4.2,turnoverBelow:5,turnoverTied:1,turnoverPercentile:62.5,turnoverSampleSize:9}};
  leader.priorAmount = {code:order.code,signalDate:'2026-11-30',asOf:'2026-11-27',recentFrom:'2026-11-23',
    baselineFrom:'2026-11-02',baselineThrough:'2026-11-20',recentMeanYuan:1.25e8,baselineMeanYuan:1e8,ratio:1.25};
  const radar = {asOf,state:'rebound',live:true,alertable:true,validUntilMs:at+30000,reboundRuleVersion:4,
    marketConfirmedAtMs:at,sectors:[group],stocks:[leader]};
  const activityScreen = {state:'pass',code:order.code,max6Pct:9,asOf:'2026-11-27'};
  const orderPayoff = {code:order.code,available:true,entry:12.3,stop:12,target:12.9,quoteAsOf:asOf,asOf:'2026-11-27',from:'2026-11-02'};
  const buy = async marketRadar => (await post({order,marketRadar,activityScreen,orderPayoff})).json();
  for (const delta of [{verifiedIndustries:89},{asOfMinuteMs:at-180000},{sharePct:3}]) {
    const snapshot = {...radar,sectors:[{...group,observedAmountShare:{...group.observedAmountShare,...delta}}]};
    const checked = parseReview({order,marketRadar:snapshot}).marketRadar;
    assert.equal(checked.sectors[0].observedAmountShare,undefined);
    assert.equal(checked.stocks.length,1);
  }
  for (const delta of [{baselineThrough:'2026-11-19'},{signalDate:'2026-12-01'},{ratio:1.5}]) {
    const snapshot = {...radar,stocks:[{...leader,priorAmount:{...leader.priorAmount,...delta}}]};
    assert.equal(parseReview({order,marketRadar:snapshot}).marketRadar.stocks[0].priorAmount,undefined);
  }
  for (const weak of [{reboundRuleVersion:1},{reboundRuleVersion:2},{reboundRuleVersion:3},{stocks:[]},
    {stocks:[{...leader,sectorCode:'BK1000'}]}, {stocks:[{...leader,leaderEvidence:{...leader.leaderEvidence,amountRank:4}}]},
    {sectors:[{...group,stabilizedAtMs:at}]}, {sectors:[{...group,marketConfirmedAtMs:at-60000}]},
    {sectors:[{...group,stabilizedAtMs:at-86400000}]}, {sectors:[{...group,formationSectorPct:-4.99}]},
    {sectors:[{...group,formationBenchmarkPct:-8}]}, {sectors:[{...group,formationBenchmarkPct:null}]},
    {sectors:[{...group,formationFrom:'2026-11-27'}]}, {sectors:[{...group,priorThrough:'2026-11-26'}]},
    ...[{stable:6},{verified:7},{earlyStable:7},{earlyExLargestAmountPct:60},{asOfMs:at-60000},{confirmationAsOfMs:at},
      {verifiedQuartiles:[3,3,3,3]},{largestStable:false},{sectorCode:'BK9999'}].map(p => ({sectors:[{...group,participation:{...participation,...p}}]})),
    ...[{turnoverState:'missing'},{turnoverTied:2},{turnoverPercentile:100},{turnoverPct:-1}].map(v=>({
      stocks:[{...leader,leaderEvidence:{...leader.leaderEvidence,...v}}]})),
    {stocks:[{...leader,payoff:{ratio:1.99}}]},{stocks:[{...leader,volumeRatio:0.99}]},
    {stocks:[{...leader,validUntilMs:at}]},{sectors:[{...group,validUntilMs:at}]}]) {
    const report = await buy({...radar,...weak});
    assert.match(report.advice.summary,/新增 0 股|等待下一次扫描/);
    assert.equal(report.advice.rotation?.alternatives?.length ?? 0,0);
    assert.equal(asked,0);
  }
  const noOrderGates = await (await post({order,marketRadar:radar})).json();
  assert.match(noOrderGates.advice.summary,/0 股/);
  const alt = {...leader,code:'600001',name:'候选甲'}, alt2 = {...leader,code:'000003',name:'候选乙'};
  const alternatives = {...radar,stocks:[alt,alt,alt2,{...leader,code:'600003',name:'第三名'}]};
  const rotated = async (account={}, plan={}, limits={}) => (await (await post({order:{...order,...account},
      marketRadar:alternatives,activityScreen,orderPayoff,plan,limits})).json()).advice;
  const flat = await rotated({holding:0});
  assert.deepEqual(flat.rotation.alternatives.map(a => a.code), ['600001','000003']);
  assert.equal(flat.rotation.validUntilMs,at+30000);
  assert.match(flat.summary,/样本.*候选甲（600001）/);
  assert.match(flat.rotation.holdingPlan,/未持有.*改选/);
  assert.match((await rotated()).rotation.holdingPlan,/先核对是否持有/);
  assert.match((await rotated({holding:5000})).rotation.holdingPlan,/触发并核实可卖数量后/);
  assert.match((await rotated({heldShares:500,sellableShares:0})).rotation.holdingPlan,/当前可卖 0 股/);
  const exit = await rotated({heldShares:500,sellableShares:200},{sellReason:'触发退出条件'});
  assert.match(exit.rotation.holdingPlan,/可卖 200 股.*在可卖范围内/);
  assert.match((await rotated({heldShares:0,availableCashYuan:0})).rotation.holdingPlan,/候选只观察/);
  assert.match((await rotated({heldShares:0},{},{position:0})).rotation.holdingPlan,/候选只观察/);
  assert.equal(asked,0);
  const passed = await buy({...radar,stocks:[alt,leader]});
  assert.equal(passed.meta.model,fakeModel); assert.equal(asked,1);
  const previous = await buy({...radar,sectors:[{...group,stabilizationFrame:'priorClose',stabilizedAtMs:Date.parse('2026-11-27T15:00:00+08:00')}]});
  assert.equal(previous.meta.model,fakeModel);
  const sell = await (await post({order:{...order,side:'卖出'},marketRadar:{...radar,stocks:[]}})).json();
  assert.equal(sell.meta.model,fakeModel); assert.equal(asked,3);
  expireWhileWaiting = true;
  const expired = await buy(radar);
  assert.match(expired.advice.summary,/过期.*0 股/); assert.equal(expired.meta.marketRadar.expired,true);
});

test('paired order comparison recomputes matched market windows and preserves separate turnover and same-slot volume', async t => {
  const asOf='2026-11-30T10:30:00+08:00', at=Date.parse(asOf);
  t.mock.method(Date,'now',()=>at+1500);
  let received;
  const post=await serve(t,{marketFor:async()=>({...market,asOf}),ask:async ({data})=>{
    received=data.orderComparison;return {model:fakeModel,advice};
  }});
  const leg=(peak,atMarketLow,current)=>({peak,atMarketLow,current,drawdownPct:100*(1-atMarketLow/peak),
    recoveredPct:100*(current-atMarketLow)/(peak-atMarketLow),reboundPct:100*(current/atMarketLow-1)});
  const pair=(subjectCode,referenceCode,subject,reference)=>({available:true,subjectCode,referenceCode,marketCode:'000300',
    asOfMs:at,referenceAsOfMs:at,peakDate:'2026-11-03',troughDate:'2026-11-25',priorThrough:'2026-11-27',subject,reference,
    recoveryGapPp:subject.recoveredPct-reference.recoveredPct,reboundGapPp:subject.reboundPct-reference.reboundPct});
  const board=leg(110,90,105),index=leg(110,100,112),stock=leg(20,18,17);
  const source={code:order.code,sectorCode:'BK1000',sectorName:'样本行业',benchmarkCode:'000300',
    sectorRecovery:pair('BK1000','000300',board,index),stockRecovery:pair(order.code,'BK1000',stock,board),
    turnoverPct:0,turnoverAsOf:asOf,volumeRatio:1.5,volumeAsOf:'2026-11-30 10:25',referenceSessions:4};
  const inspect=async v=>{ await post({order,orderComparison:v}); return received; };
  let result=await inspect(source);
  assert.equal(result.stockRecovery.subjectRecoveredPct,-50);
  assert.equal(result.sectorRecovery.referenceRecoveredPct,120);
  assert.equal(result.turnoverPct,0);
  assert.equal(result.volumeRatio,1.5);
  assert.equal(result.stockRecovery.subject,undefined);
  result=await inspect({...source,stockRecovery:{...source.stockRecovery,recoveryGapPp:99},
    volumeAsOf:'2026-11-30 09:55',turnoverAsOf:'2026-11-30T11:00:00+08:00'});
  assert(result.sectorRecovery);
  assert(!result.stockRecovery && !Object.hasOwn(result,'turnoverPct') && !Object.hasOwn(result,'volumeRatio'));
  const shallow={...source.stockRecovery,available:false,subjectPeak:100,subjectAtMarketLow:99.8,formationChangePct:-0.2,
    reason:'此处不使用客户端自由文本'};
  result=await inspect({...source,stockRecovery:shallow});
  assert.equal(result.stockRecovery.available,false);
  assert.match(result.stockRecovery.reason,/回落不足1%/);
  assert.equal(result.stockRecovery.recoveryGapPp,undefined);
  const rendered=await (await post({order,orderComparison:{...source,stockRecovery:shallow}})).json();
  assert.match(rendered.advice.market,/个股对照.*回落不足1%/);
  result=await inspect({...source,stockRecovery:{...shallow,formationChangePct:-3}});
  assert.equal(result.stockRecovery,undefined);
  assert.equal(await inspect({...source,code:'600999'}),undefined);
});

test('paired stock note can lower the upside and a market order is observation only', async t => {
  const stamp = '2026-11-30T10:30:00+08:00';
  t.mock.method(Date,'now',() => Date.parse(stamp) + 1500);
  const post = await serve(t,{marketFor:async () => ({...market,asOf:stamp}),notesFor:async () =>
    ({context:{code:order.code,plan:{'计划卖出价':'12.60'}},status:'已匹配'})});
  const sample = {code:order.code,available:true,entry:12.3,stop:12,target:13.2,quoteAsOf:stamp,asOf:'2026-11-27',from:'2026-11-02'};
  const adjusted = await (await post({order,orderPayoff:sample})).json();
  assert.equal(adjusted.meta.orderPayoff.ratio,1); assert.equal(adjusted.meta.orderPayoff.targetSource,'已有计划目标');
  const quoteOnly = await (await post({order:{...order,type:'市价',price:null},orderPayoff:sample})).json();
  assert.equal(quoteOnly.meta.orderPayoff.observationOnly,true);
});

test('HTTP review combines actual CSV and matched SQLite notes with dated quotes in a fresh Responses API call', async t => {
  const dir = await mkdtemp(join(tmpdir(), 'trade-review-test-'));
  t.after(() => rm(dir, {recursive:true, force:true}));
  const privateMarker = 'test-private-value';
  await writeFile(join(dir, 'fills.csv'), [
    '成交日期,证券代码,操作,成交价格,成交数量,资金账号',
    '20261112,600000,买入,11.65,100,' + privateMarker,
    '20261117,600000,卖出,11.55,100,' + privateMarker,
  ].join('\n'));
  const backup = join(dir, 'stocknotes_sample.db');
  const db = new DatabaseSync(backup);
  try {
    db.exec('CREATE TABLE stock_items (id INTEGER PRIMARY KEY, code TEXT, op_delete INTEGER, p_price_remark TEXT, r_hold_status INTEGER, r_note TEXT)');
    const stock = db.prepare('INSERT INTO stock_items VALUES(?,?,?,?,?,?)');
    stock.run(1, '600000', 0, '核对计划价', 3, JSON.stringify([{insert:'复盘笔记内容'}]));
    stock.run(2, '000001', 0, privateMarker, 0, '');
    db.exec('CREATE TABLE stock_trades (id INTEGER PRIMARY KEY, stock_id INTEGER, remark TEXT)');
    const remark = db.prepare('INSERT INTO stock_trades VALUES(?,?,?)');
    remark.run(1, 1, '操作复盘备注');
    remark.run(2, 2, privateMarker);
  } finally { db.close(); }
  const backupDate = new Date('2026-11-20T10:00:00+08:00');
  await utimes(backup, backupDate, backupDate);
  const inputCalls = [];
  const post = await serve(t, {
    historyDirectory:dir, historyFor:undefined, notesFor:undefined,
    marketFor:code => getMarketContext(code, {
      now:Date.parse('2026-11-24T10:02:00+08:00'),
      fetchImpl:async () => new Response(quoteLine('sh600000', '12.3', '12.1', '20261124100130') +
        quoteLine('sh000001', '3400', '3380', '20261124100124')),
    }),
    ask:options => callGPT({...options, http:async (url, request) => {
      assert.equal(url, 'https://api.openai.com/v1/responses');
      assert.equal(request.method, 'POST');
      assert.equal(request.headers.Authorization, 'Bearer ' + apiKey);
      assert.ok(request.signal instanceof AbortSignal);
      const body = JSON.parse(request.body);
      assert.equal(body.store, false);
      assert.equal(body.model, 'test-requested-model');
      assert.equal(body.text.format.type, 'json_schema');
      assert.equal(body.text.format.strict, true);
      assert.equal(body.text.format.schema.additionalProperties, false);
      assert.deepEqual(body.text.format.schema.required.toSorted(), Object.keys(advice).toSorted());
      assert.doesNotMatch(request.body, new RegExp(privateMarker));
      inputCalls.push(JSON.parse(body.input));
      return modelReply();
    }}),
  });
  const ticket = {
    order:{...order, screenshot:privateMarker}, screenshot:privateMarker,
    plan:{entry:'已满足', ignored:privateMarker}, limits:{amount:'2000'}, ignored:privateMarker,
  };
  for (let attempt = 1; attempt <= 2; attempt++) {
    const response = await post(ticket);
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    const {advice:actual, meta} = await response.json();
    assert.deepEqual(actual, advice);
    assert.equal(meta.model, fakeModel);
    assert.match(meta.screenerSummary, /当日比价变动.*行业比价与同刻量比尚未核对/);
    assert.ok(Number.isFinite(Date.parse(meta.generatedAt)));
    assert.deepEqual([meta.historyCount, meta.historyStart, meta.historyEnd], [2, '2026-11-12', '2026-11-17']);
    assert.deepEqual([meta.marketSource, meta.marketAsOf, meta.marketFreshness], ['腾讯自选股', '2026-11-24T10:01:30+08:00', '盘中快照']);
    assert.deepEqual([meta.marketName, meta.marketPrice], ['Test',12.3]);
    assert.match(meta.notesStatus, /600000/);
    assert.match(meta.notesStatus, /2026-11-20/);
    assert.equal(inputCalls.length, attempt);
    const input = inputCalls.at(-1);
    assert.equal(input.order.price, 12.3);
    assert.equal(input.order.quantity, 100);
    assert.equal(input.limits.amount, 2000);
    assert.equal(input.plan.entry, '已满足');
    assert.equal(input.stockNotes.plan['手记操作状态'], '停卖');
    assert.equal(input.stockNotes.note, '复盘笔记内容');
    assert.deepEqual(input.stockNotes.recentTradeRemarks, ['操作复盘备注']);
    assert.equal(input.notesStatus, meta.notesStatus);
    assert.equal(input.history.recentTrades.length, 2);
    assert.equal(input.market.benchmark.asOf, '2026-11-24T10:01:24+08:00');
  }
  const sell = await post({order:{...order,side:'卖出'},plan:{sellReason:'触发退出条件'}});
  assert.equal(sell.status, 200);
  const local = await sell.json();
  assert.match(local.advice.summary, /退出条件触发.*停卖/);
  assert.match(local.advice.actions.join(''), /原退出比例.*可卖数量/);
  assert.equal(inputCalls.length, 2);
});

test('paired review blocks proven limit and note violations locally and preserves feasible orders', async t => {
  let calls = 0, noteState = '';
  const post = await serve(t, {ask:() => {calls++; return {advice, model:fakeModel};},
    notesFor:async () => ({context:{code:order.code, plan:{'手记操作状态':noteState}}, status:'匹配笔记'})});
  async function blocked(ticket, reason) {
    const before = calls, response = await post(ticket);
    assert.equal(response.status, 200);
    const result = await response.json();
    assert.equal(calls, before);
    assert.match(result.advice.summary, reason);
    assert.ok(result.advice.decisionTitle && result.advice.actions.length);
    assert.ok(Number.isFinite(Date.parse(result.meta.generatedAt)));
    assert.equal(result.meta.marketAsOf, market.asOf);
    assert.equal(result.meta.marketName, undefined);
    assert.equal(result.meta.marketPrice, undefined);
  }
  await blocked({order,limits:{amount:800}}, /800 元的单笔上限/);
  await blocked({order:{...order,side:'卖出'},limits:{amount:800}}, /800 元的单笔上限/);
  const decimalOrder = {...order,price:0.1001,assets:333,holding:6.64};
  await blocked({order:decimalOrder,limits:{amount:10.009}}, /10.009 元的单笔上限/);
  await blocked({order:{...decimalOrder,quantity:101},limits:{position:5}}, /已有持仓.*5% 上限/);
  await blocked({order:{...order,assets:1000},limits:{position:50}}, /仅本单金额/);
  const marketOrder = {...order,type:'市价',price:null};
  await blocked({order:{...marketOrder,assets:100,holding:5},limits:{position:5}}, /没有新增额度/);
  await blocked({order:marketOrder,limits:{amount:0}}, /上限为零/);
  noteState = '停买';
  await blocked({order:marketOrder}, /停买/);
  noteState = '锁仓';
  await blocked({order:{...order,side:'卖出'}}, /锁仓/);
  noteState = '';
  for (const ticket of [
    {order:decimalOrder,limits:{amount:10.01,position:5}},
    {order:{...marketOrder,assets:100,holding:1},limits:{amount:800,position:5}},
    {order:{...order,side:'卖出',assets:1000,holding:500},limits:{position:5}},
  ]) assert.equal((await post(ticket)).status, 200);
  assert.equal(calls, 3);
});

test('missing or wrong pairing, malformed tickets and unknown routes never dispatch GPT', async t => {
  let calls = 0;
  const post = await serve(t, {ask:() => {calls++; return {advice, model:fakeModel};}});
  for (const authorization of ['', 'Bearer invalid-token', 'Bearer test-phone-pairinx']) {
    assert.equal((await post({order}, {headers:{authorization}})).status, 401);
  }
  assert.equal((await post({order}, {path:'/v1/missing'})).status, 404);
  assert.equal((await post({order}, {headers:{'content-type':'text/plain'}})).status, 415);
  assert.equal((await post(null, {body:'{'})).status, 400);
  assert.equal((await post({order:{...order, quantity:0}})).status, 400);
  assert.equal((await post({order:{...order, type:'市价'}})).status, 400);
  assert.equal((await post({order:{...order, price:null}})).status, 400);
  assert.equal((await post({order, notes:'x'.repeat(20000)})).status, 413);
  assert.equal(calls, 0);
});

test('market-order sell and missing notes still send real, price-less context', async t => {
  let received;
  const post = await serve(t, {ask:options => callGPT({...options, http:async (_url, request) => {
    received = JSON.parse(JSON.parse(request.body).input);
    return modelReply();
  }})});
  const result = await post({order:{...order, type:'市价', side:'卖出', price:null}, plan:{sellReason:'主动降低风险'}});
  assert.equal(result.status, 200);
  assert.equal(received.order.price, null);
  assert.equal(received.plan.sellReason, '主动降低风险');
  assert.equal(received.stockNotes, null);
  assert.match((await result.json()).meta.notesStatus, /未提供/);
});

test('missing credentials, empty records and stale or mismatched quotes fail before the model', async t => {
  for (const [options, status] of [
    [{apiKey:''}, 503],
    [{historyFor:async () => ({tradeCount:0})}, 422],
    [{marketFor:async () => ({...market, usableForCurrentMarket:false, usableForReview:false, ageMinutes:18})}, 422],
    [{marketFor:async () => ({...market, code:'000001'})}, 422],
    [{marketFor:async () => ({...market, requiresFreshQuote:false, usableForReview:false, ageMinutes:9 * 1440})}, 422],
    [{marketFor:async () => { throw new Error('unfiltered internal message'); }}, 422],
  ]) {
    let calls = 0;
    const post = await serve(t, {...options, ask:() => {calls++;}});
    const result = await post();
    assert.equal(result.status, status);
    assert.equal(calls, 0);
    const body = await result.json();
    assert.ok(body.error);
    assert.equal(body.advice, undefined);
    assert.doesNotMatch(body.error, /unfiltered internal message/);
  }
});

test('during a long exchange holiday only the latest completed session can reach the model', async t => {
  let stamp = '20260213150000', calls = 0;
  const post = await serve(t, {marketFor:code => getMarketContext(code, {
    now:Date.parse('2026-02-23T10:20:00+08:00'),
    fetchImpl:async () => new Response(quoteLine('sh600000','12.3','12.1',stamp)),
  }), ask:() => {calls++; return {advice, model:fakeModel};}});
  assert.equal((await post()).status, 200);
  stamp = '20260212150000';
  assert.equal((await post()).status, 422);
  assert.equal(calls, 1);
});

test('provider errors, refusals and incomplete output do not become advice', async t => {
  const codeResponse = code => Response.json({error:{code,message:'test-provider-diagnostics'}},{status:429});
  const cases = [
    [() => { throw new TypeError('test-provider-diagnostics'); }, /电脑.*连接失败.*代理已开启/],
    [() => { throw new DOMException('test-provider-diagnostics','TimeoutError'); }, /超时.*电脑.*代理已开启/],
    [() => new Response(new ReadableStream({start(c) { c.error(new TypeError('test-provider-diagnostics')); }})), /连接失败.*代理已开启/],
    [() => new Response('test-provider-diagnostics', {status:407}), /电脑.*代理要求认证/],
    [() => new Response('test-provider-diagnostics', {status:401}), /Key 无效/],
    [() => new Response('test-provider-diagnostics', {status:503}), /服务暂时不可用.*503/],
    [() => codeResponse('insufficient_quota'), /额度已不足/],
    [() => codeResponse('rate_limit_exceeded'), /触发速率限制/],
    [() => new Response('test-provider-diagnostics', {status:429}), /HTTP 429/],
    [() => modelReply({type:'refusal', refusal:'refused'}), /没有返回完整的分析/],
    [() => modelReply({type:'output_text', text:JSON.stringify(advice)}, 'incomplete'), /没有返回完整的分析/],
    [() => modelReply({type:'output_text', text:'{}'}), /没有返回完整的分析/],
  ];
  let reply, calls = 0;
  const post = await serve(t, {ask:options => callGPT({...options, http:async () => { calls++; return reply(); }})});
  for (const [makeReply,expected] of cases) {
    reply = makeReply;
    const result = await post();
    assert.equal(result.status, 502);
    const body = await result.json();
    assert.match(body.error,expected);
    assert.equal(body.advice, undefined);
    assert.doesNotMatch(body.error, /test-provider-diagnostics/);
  }
  assert.equal(calls,cases.length);
});

test('disconnect aborts the model transport and allows a later review', {timeout:6000}, async t => {
  const started = Promise.withResolvers();
  const canceled = Promise.withResolvers();
  let calls = 0;
  const post = await serve(t, {ask:options => callGPT({...options, http:async (_url, request) => {
    calls++;
    if (calls > 1) return modelReply();
    started.resolve();
    return new Promise((_resolve, reject) => {
      request.signal.addEventListener('abort', () => {
        canceled.resolve();
        reject(new Error('simulated canceled transport'));
      }, {once:true});
    });
  }})});
  const controller = new AbortController();
  const original = post({order}, {signal:controller.signal}).catch(err => err);
  await started.promise;
  assert.equal((await post()).status, 429);
  assert.equal(calls, 1);
  controller.abort();
  assert.equal((await original).name, 'AbortError');
  await canceled.promise;
  const retried = await post();
  assert.equal(retried.status, 200);
  assert.equal(calls, 2);
});
