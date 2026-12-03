// node tools/ledger-entry-exit.mjs attribution.json flows.json panel.json private-output-dir
import fs from 'node:fs';
import path from 'node:path';
import {peer} from './ledger-market-data.mjs';

const [roundFile, flowFile, panelFile, outDir] = process.argv.slice(2);
if (!outDir) throw Error('Expected rounds, flows, public daily panel, private output directory.');
const read = f => JSON.parse(fs.readFileSync(f, 'utf8'));
const {rounds, scope} = read(roundFile);
const flows = read(flowFile);
const panel = read(panelFile);
const {dates, market} = panel;
const indices = new Map(dates.map((d, i) => [d, i]));
const marketCode = '000300';
const close = 2, low = 3, high = 4, amount = 5, turnover = 6, volume = 7;
const positive = x => Number.isFinite(x) && x > 0;
const finite = x => Number.isFinite(x);
const pct = (x, y) => positive(x) && positive(y) ? 100 * (x / y - 1) : null;
const sub = (x, y) => finite(x) && finite(y) ? x - y : null;
const average = a => a.length ? a.reduce((x, y) => x + y, 0) / a.length : null;
const median = a => {
  if (!a.length) return null;
  a = a.slice().sort((x, y) => x - y);
  return (a[Math.floor((a.length - 1) / 2)] + a[Math.floor(a.length / 2)]) / 2;
};
const round = x => finite(x) ? Math.round(x * 10000) / 10000 : null;
const money = x => Math.round(x * 100) / 100;
function compound(start, end, change) {
  if (!Number.isInteger(start) || !Number.isInteger(end) || start < 0 || end >= dates.length || start > end) return null;
  let capital = 1;
  for (let day = start; day <= end; day++) {
    const r = change(dates[day]);
    if (!finite(r) || r <= -100) return null;
    capital *= 1 + r / 100;
  }
  return (capital - 1) * 100;
}
function distanceToMA(i, length, change) {
  if (!Number.isInteger(i) || i < length-1) return null;
  let scaled=1, sum=1;
  for(let j=i;j>i-length+1;j--) {
    const r=change(dates[j]);
    if(!finite(r)||r<=-100) return null;
    scaled/=1+r/100; sum+=scaled;
  }
  return 100*(length/sum-1);
}
function recentMarketRebound(asOf, index) {
  if (!Number.isInteger(asOf) || asOf<20) return null;
  let nav=1, peak=nav, peakAt=asOf-20, maxDrop=0, top, bottom, bottomNav;
  for(let i=asOf-19;i<=asOf;i++) {
    const ret=index(dates[i]); if(!finite(ret))return null;
    nav*=1+ret/100;
    if(nav>=peak){peak=nav;peakAt=i;}
    const dd=1-nav/peak;
    if(dd>=maxDrop){maxDrop=dd;top=peakAt;bottom=i;bottomNav=nav;}
  }
  const rebound=pct(nav,bottomNav);
  return maxDrop>=0.03 && asOf-bottom>=1 && asOf-bottom<=5 && rebound>=1 ? {top,bottom,rebound} : null;
}
function category(value, limits, names) {
  if (!finite(value)) return null;
  const i = limits.findIndex(limit => value < limit);
  return names[i < 0 ? names.length - 1 : i];
}

const dayFills = new Map();
for (const r of flows) {
  const key = r.stockCode + '/' + r.entryDate;
  const buy = ['买入','证券买入','股票买入'].includes(r.opName);
  if (!buy && !['卖出','证券卖出','股票卖出'].includes(r.opName)) continue;
  const qty = Math.abs(+r.entryCount);
  const gross = Math.abs(+r.entryMoney) || qty * +r.entryPrice;
  if (!positive(qty) || !positive(gross)) continue;
  let record = dayFills.get(key);
  if (!record) { record = {buyQty:0, buyMoney:0, sellQty:0, sellMoney:0}; dayFills.set(key, record); }
  record[buy ? 'buyQty' : 'sellQty'] += qty;
  record[buy ? 'buyMoney' : 'sellMoney'] += gross;
}

function fillPrices(code, date, side, bars) {
  const d = dayFills.get(code + '/' + date), b = bars[date];
  if (!d || !b) return {};
  const p = d[side + 'Money'] / d[side + 'Qty'];
  // Allow half-a-fen rounding in reconciled gross/quantity.
  if (!positive(p) || !(b[low] > 0 && b[high] >= b[low]) || p < b[low] - 0.0051 || p > b[high] + 0.0051) return {};
  const vwap = 100 * b[amount] / b[volume];
  // Daily published amount/volume can be rounded. Reject sources in inconsistent units.
  const validVWAP = positive(vwap) && vwap >= b[low] - 0.015 && vwap <= b[high] + 0.015;
  return {price:p, versusOpen:pct(p,b[1]), versusVWAP:validVWAP ? pct(p,vwap) : null,
    rangePct:b[high] / b[low] >= 1.005 ? Math.max(0,Math.min(100,100 * (p - b[low]) / (b[high] - b[low]))) : null};
}

function describeRound(r) {
  const bars = panel.stocks[r.code]?.bars || {};
  const start = indices.get(r.start), end = indices.get(r.end);
  const share = date => bars[date]?.[0], index = date => market[marketCode]?.[date]?.[0];
  const industry = date => peer(panel, r.code, date)?.ret;
  const buy = fillPrices(r.code,r.start,'buy',bars), sell = fillPrices(r.code,r.end,'sell',bars);
  const v = {code:r.code, start:r.start, end:r.end, pnl:r.pnl, ret:r.ret, buy:r.buy, downAdd:r.downAdd,
    outcome:r.pnl > 0 ? '盈利' : r.pnl < 0 ? '亏损' : '持平', ordinaryTradingDays: end - start,
    entryVsOpen:buy.versusOpen, entryVsVWAP:buy.versusVWAP, entryRangePct:buy.rangePct,
    exitVsOpen:sell.versusOpen, exitVsVWAP:sell.versusVWAP, exitRangePct:sell.rangePct};
  for (const window of [1,5,20]) {
    const stk = compound(start-window,start-1,share), sect = compound(start-window,start-1,industry);
    const mkt = compound(start-window,start-1,index);
    v['preStock'+window] = stk; v['preIndustry'+window] = sect; v['preIndex'+window] = mkt;
    v['preStockVsIndustry'+window] = sub(stk,sect); v['preIndustryVsIndex'+window] = sub(sect,mkt);
  }
  const prev = bars[dates[start-1]];
  v.preTurnover = prev?.[turnover] ?? null;
  const amounts = dates.slice(Math.max(0,start-6), Math.max(0,start-1)).map(d=>bars[d]?.[amount]);
  v.preAmountRatio = prev && positive(prev[amount]) && amounts.length === 5 && amounts.every(positive) ? prev[amount] / average(amounts) : null;
  const dayBefore = dates[start-1], day = bars[r.start];
  const rebound=recentMarketRebound(start-1,index);
  if(rebound) {
    const s=compound(rebound.bottom+1,start-1,share), b=compound(rebound.bottom+1,start-1,industry);
    v.reboundStockVsIndustry=sub(s,b); v.reboundIndustryVsIndex=sub(b,rebound.rebound);
    const stockFall=compound(rebound.top+1,rebound.bottom,share);
    // Fraction of the price loss regained using a common peak/trough and completed daily changes.
    v.recoveredFraction=stockFall< -1 && finite(s) ? (1+stockFall/100)*s / (-stockFall):null;
  }
  v.entryGap = day && positive(day[8]) ? pct(day[1],day[8]) : null;
  v.preIndustryBreadth = dayBefore ? peer(panel,r.code,dayBefore)?.breadth : null;
  for(const w of [5,20]) {
    v['preStockMA'+w]=distanceToMA(start-1,w,share);
    v['preIndustryMA'+w]=distanceToMA(start-1,w,industry);
    v['preIndexMA'+w]=distanceToMA(start-1,w,index);
  }
  // A within-session buy/sell price has no matching intraday timestamp; close-to-close excess has one common mark.
  for (const horizon of [1,5]) {
    for (const [prefix,i] of [['entry',start],['exit',end]]) {
      const stock = compound(i+1,i+horizon,share), sector = compound(i+1,i+horizon,industry), b = compound(i+1,i+horizon,index);
      v[prefix+'NextStock'+horizon] = stock;
      v[prefix+'NextVsIndustry'+horizon] = sub(stock,sector);
      v[prefix+'NextVsIndex'+horizon] = sub(stock,b);
      const price = prefix === 'entry' ? buy.price : sell.price;
      const bar = bars[dates[i]];
      v[prefix+'FillToNext'+horizon] = positive(price) && bar && finite(stock) ? (((bar[close]/price)*(1+stock/100))-1)*100 : null;
    }
  }
  // Only fixed-share positions: a single buy day and one final sell day. Intervening completed closes
  // precede the sale and are outside the A-share T+1 restriction on the purchase date.
  v.givebackPeak = null;
  if (r.buyDays===1 && r.sellDays===1 && end>=start+2 && positive(buy.price) && positive(sell.price)) {
    let peak = -Infinity, valid = true;
    for (let i=start+1;i<=end;i++) {
      const b=bars[dates[i]], prior=bars[dates[i-1]];
      if (!b || !prior || !finite(b[0]) || Math.abs(pct(b[close],prior[close])-b[0])>0.1) {valid=false;break;}
      if (i<end) peak=Math.max(peak,pct(b[close],buy.price));
    }
    if (valid) v.givebackPeak = peak;
  }
  return v;
}

const data = rounds.map(describeRound);
const periods = {'全期':()=>true,'截至2025年底':v=>v.end<'2026-01-01','2026年新建并平仓':v=>v.start>='2026-01-01'};
function stats(list, field, groupDate) {
  const map=new Map(), values=[];
  for (const r of list) if (finite(r[field])) {
    const key=r[groupDate];
    if (!map.has(key)) map.set(key,[]);
    map.get(key).push(r[field]);
    values.push(r[field]);
  }
  const dayMeans=[...map.values()].map(average);
  return {n:values.length,dates:map.size,mean:round(average(values)),median:round(median(values)),
    positivePct:round(average(values.map(x=>x>0?100:0))),dayEqualMean:round(average(dayMeans))};
}
function typeOf(row,key) {
  switch(key) {
    case 'preStock5': return category(row.preStock5,[-5,0,5,20],['跌超过5%','跌0至5%','涨0至5%','涨5至20%','涨至少20%']);
    case 'preMA5': {
      const s=row.preStockMA5, b=row.preIndustryMA5, m=row.preIndexMA5;
      if(![s,b,m].every(finite))return null;
      return [s,b,m].filter(x=>x>0).length+'层在MA5上方';
    }
    case 'reboundLeadership': {
      const s=row.reboundStockVsIndustry, b=row.reboundIndustryVsIndex;
      return finite(s)&&finite(b)? (s>0?'股领涨':'股落后')+(b>0?'板领涨':'板落后'):null;
    }
    case 'reboundRecovery':return category(row.recoveredFraction,[0.5,1],['收复前段跌幅不到一半','收复一半至未全收复','已全数收复']);
    case 'preStockMA20': return category(row.preStockMA20,[-5,0,5,15],['低于均线5%以上','低于均线0至5%','高于均线0至5%','高于均线5至15%','高于均线至少15%']);
    case 'preIndex5': return category(row.preIndex5,[-2,0,2],['大盘跌超过2%','大盘跌0至2%','大盘涨0至2%','大盘涨至少2%']);
    case 'preStrength5': case 'preStrength20': {
      const horizon=key.endsWith('20')?20:5;
      const s=row['preStockVsIndustry'+horizon],b=row['preIndustryVsIndex'+horizon];
      return finite(s)&&finite(b)? (s>0?'股强':'股弱')+(b>0?'板强':'板弱'):null;
    }
    case 'preAmountRatio': return category(row.preAmountRatio,[0.8,1.2],['缩量<0.8','0.8至1.2','放量≥1.2']);
    case 'preTurnover': return category(row.preTurnover,[2,5,10],['低于2%','2至5%','5至10%','至少10%']);
    case 'preTurnoverWide': return category(row.preTurnover,[2,5],['低于2%','2至5%','至少5%']);
    case 'entryGap': return category(row.entryGap,[-1,1],['低开超过1%','平开附近','高开至少1%']);
    case 'entryRangePct': return category(row.entryRangePct,[25,75],['下四分位','中间一半','上四分位']);
    case 'exitRangePct': return category(row.exitRangePct,[25,75],['下四分位','中间一半','上四分位']);
    case 'entryVsVWAP': return category(row.entryVsVWAP,[-0.5,0.5],['低于均价0.5%以上','均价附近','高于均价0.5%以上']);
    case 'exitVsVWAP': return category(row.exitVsVWAP,[-0.5,0.5],['低于均价0.5%以上','均价附近','高于均价0.5%以上']);
    case 'preIndustryBreadth': return category(row.preIndustryBreadth,[35,65],['少于35%上涨','35至65%上涨','至少65%上涨']);
    case 'outcome': return row.outcome;
    case 'downAdd': return row.downAdd?'有低价加买':'其余';
    case 'lossDownAdd': return row.outcome+(row.downAdd?'有低价加买':'其余');
    default: return '所有';
  }
}
const groupKeys=['all','preStock5','preIndex5','preStrength5','preStrength20','preMA5','preStockMA20','reboundLeadership','reboundRecovery','preAmountRatio','preTurnover','entryGap','preIndustryBreadth','entryRangePct','entryVsVWAP','exitRangePct','exitVsVWAP','outcome','downAdd','lossDownAdd'];
function onCommonDates(list,key,groupA,groupB,field,dateKey) {
  const by=new Map();
  for(const r of list) {
    if (!finite(r[field]))continue;
    const label=typeOf(r,key);
    if(label!==groupA&&label!==groupB)continue;
    const pair=by.get(r[dateKey])||[[],[]];
    pair[label===groupA?0:1].push(r[field]);
    by.set(r[dateKey],pair);
  }
  const datedPairs=[...by.entries()].filter(([, [a,b]])=>a.length&&b.length);
  const pairs=datedPairs.map(([,pair])=>pair);
  const a=pairs.map(p=>average(p[0])), b=pairs.map(p=>average(p[1]));
  const differences=a.map((v,i)=>v-b[i]);
  const byMonth=new Map();
  for (const [i,[date]] of datedPairs.entries()){
    const month=date.slice(0,7);
    if(!byMonth.has(month))byMonth.set(month,[]);
    byMonth.get(month).push(differences[i]);
  }
  const monthly=[...byMonth.values()].map(average);
  return {key,groupA,groupB,field,dates:pairs.length,nA:pairs.reduce((t,p)=>t+p[0].length,0),
    nB:pairs.reduce((t,p)=>t+p[1].length,0),meanA:round(average(a)),meanB:round(average(b)),
    meanDiff:round(average(differences)),medianDiff:round(median(differences)),
    negativeDates:differences.filter(v=>v<0).length,months:monthly.length,
    negativeMonths:monthly.filter(v=>v<0).length,monthEqualMeanDiff:round(average(monthly))};
}
function summarize(list) {
  const groups={};
  for (const key of groupKeys) {
    const by=new Map();
    for (const r of list) {
      const cat=typeOf(r,key);
      if (!cat) continue;
      if (!by.has(cat)) by.set(cat,[]);
      by.get(cat).push(r);
    }
    groups[key]={};
    for (const [name, rows] of by) {
      const s={n:rows.length,codes:new Set(rows.map(r=>r.code)).size,buyDays:new Set(rows.map(r=>r.start)).size,sellDays:new Set(rows.map(r=>r.end)).size,
        pnl:money(rows.reduce((sum,r)=>sum+r.pnl,0)),buyAmount:money(rows.reduce((sum,r)=>sum+r.buy,0)),realizedPct:stats(rows,'ret','start')};
      const keys=['entryNextStock1','entryNextStock5','entryNextVsIndustry5','entryNextVsIndex5','entryFillToNext5',
        'exitNextStock1','exitNextStock5','exitNextVsIndustry1','exitNextVsIndustry5','exitNextVsIndex5','exitFillToNext1','exitFillToNext5'];
      if (key==='all') keys.push('entryVsVWAP','exitVsVWAP','entryVsOpen','exitVsOpen','preStock5','preStock20');
      for (const field of keys) s[field]=stats(rows,field,field.startsWith('exit')?'end':'start');
      if(['all','outcome','lossDownAdd'].includes(key)) {
        const comparable=rows.filter(r=>[r.exitFillToNext5,r.exitNextVsIndustry5,r.exitNextVsIndex5].every(finite));
        s.postSaleJoint={n:comparable.length,aboveSaleAndBoth:comparable.filter(r=>r.exitFillToNext5>0&&r.exitNextVsIndustry5>0&&r.exitNextVsIndex5>0).length,
          belowSaleAndBoth:comparable.filter(r=>r.exitFillToNext5<0&&r.exitNextVsIndustry5<0&&r.exitNextVsIndex5<0).length};
      }
      groups[key][name]=s;
    }
  }
  const peaks=list.filter(r=>finite(r.givebackPeak)), near=peaks.filter(r=>r.givebackPeak>=3),
    giveback=near.filter(r=>r.pnl<=0);
  const commonDates=[
    onCommonDates(list,'preStrength5','股强板强','股弱板弱','entryNextVsIndustry5','start'),
    onCommonDates(list,'preStrength20','股强板强','股弱板弱','entryNextVsIndustry5','start'),
    onCommonDates(list,'preAmountRatio','放量≥1.2','缩量<0.8','entryNextVsIndex5','start'),
    onCommonDates(list,'preTurnoverWide','至少5%','低于2%','entryNextVsIndustry5','start'),
    onCommonDates(list,'entryGap','低开超过1%','平开附近','entryNextVsIndustry5','start'),
    onCommonDates(list,'preStockMA20','高于均线5至15%','高于均线0至5%','entryNextVsIndustry5','start'),
    onCommonDates(list,'entryVsVWAP','高于均价0.5%以上','低于均价0.5%以上','ret','start'),
    onCommonDates(list,'outcome','亏损','盈利','exitNextVsIndustry5','end')
  ].filter(x=>x.dates);
  return {groups,commonDates,peakGiveback:{fixedSizeMeasurable:peaks.length,above3:near.length,closedFlatOrLoss:giveback.length,
    gross:money(giveback.reduce((a,r)=>a+r.pnl,0))}};
}
const views={};
for(const [label,f] of Object.entries(periods)) views[label]=summarize(data.filter(f));
const output={scope:{cutoff:scope.asOf,rounds:rounds.length,market:marketCode,periods:Object.keys(periods),
  definitions:{
    cohort:'以空仓到再次清仓为一轮。阶段复核按截至2025年底已结束、2026年新开并结束两组切分，跨年轮次只进入全期。',
    peer:'按面板行业快照等权，逐日剔除本股。同行至少3只，行业当日报价覆盖成员至少2/3。每日涨幅复利。',
    pre:'以首次买入前一交易日收盘为截止日。entryGap 用开仓日开盘价，entry/exit 对全天均价和振幅为事后执行质量。',
    fill:'开仓日全部买入或清仓日全部卖出的成交额除以股数，与该日股价高低交叉核对。',
    future:'entryNext/exitNext 自当日收盘至市场日历第1、5个收盘，和参照时间同步。FillToNext 从实际当日成交均价起算。',
    stats:'mean 按轮次等权，dayEqualMean 先在开仓日/清仓日内平均，再在各日之间等权。pnl 为完整轮次毛盈亏，非模拟固定持有收益。'
  }},views};
fs.mkdirSync(outDir,{recursive:true});
fs.writeFileSync(path.join(outDir,'entry-exit-summary.json'),JSON.stringify(output,null,2));
fs.writeFileSync(path.join(outDir,'entry-exit-observations.json'),JSON.stringify(data));
fs.writeFileSync(path.join(outDir,'买卖点与量价核验.md'),writeReview(views,scope));
console.log(JSON.stringify({file:path.join(outDir,'entry-exit-summary.json'),n:data.length,complete:stats(data,'preStockVsIndustry5','start').n}));

function writeReview(views,scope) {
  const [full,early,late]=Object.values(views);
  const periods=[full,early,late];
  const all=v=>v.groups.all['所有'];
  const num=(x,n=2)=>Number.isFinite(x)?x.toLocaleString('zh-CN',{minimumFractionDigits:n,maximumFractionDigits:n}):'—';
  const signed=(x,n=2)=>finite(x)&&x>0?'+'+num(x,n):num(x,n);
  const total=all(full), current=all(late);
  const strength=full.commonDates.find(x=>x.key==='preStrength5');
  const matchedKeys=['preTurnoverWide','preStockMA20','entryGap','preStrength5','preStrength20','preAmountRatio'];
  const headings=['前日换手率 ≥5% 对 <2%','前收盘高于 MA20 的 5% 至 <15% 对 0% 至 <5%','低开逾1% 对开盘涨跌在 −1% 至 <1%','买前5日股、板双强对双弱','买前20日股、板双强对双弱','前日成交额比 ≥1.2 对 <0.8'];
  const selected=[['preTurnover','低于2%'],['preTurnover','2至5%'],['preTurnover','5至10%'],['preTurnover','至少10%'],['preStockMA20','高于均线0至5%'],['preStockMA20','高于均线5至15%'],['preStockMA20','高于均线至少15%'],['entryGap','低开超过1%'],['preMA5','3层在MA5上方'],['reboundLeadership','股领涨板领涨'],['reboundLeadership','股落后板落后']];
  const out=[
    '# 买卖点与量价核验',
    '',
    `账本覆盖 ${scope.start} 至 ${scope.asOf}。可重建的普通 A 股完整交易共 ${total.n} 轮，涉及 ${total.codes} 只股票、${total.buyDays} 个首买日和 ${total.sellDays} 个清仓日。每轮从空仓建仓开始，到同股持仓归零结束。`,
    '',
    '## 买前应该多核哪三项',
    '',
    '只在你同一天买过两类股票时比较。先求当日各组个股未来五个交易日超额收益的平均数，再按日期等权。正数表示左组随后表现更强。前三行分别检验高换手、偏离均线和低开，均以个股相对同行衡量。成交额比一行以个股相对沪深300衡量。',
    '',
    '| 当时可核验的条件 | 同日比较天数 | 两组有效轮数 | 全期均差（百分点） | 日差中位数 | 左组落后天数 | 截至2025年／2026年开平（天数，均差） |',
    '|---|---:|---:|---:|---:|---:|---|'
  ];
  for(const [i,key] of matchedKeys.entries()) {
    const [f,e,l]=periods.map(v=>v.commonDates.find(x=>x.key===key));
    if(!f||!e||!l)continue;
    out.push(`| ${headings[i]} | ${f.dates} | ${f.nA}／${f.nB} | ${signed(f.meanDiff)} | ${signed(f.medianDiff)} | ${f.negativeDates} | ${e.dates}天，${signed(e.meanDiff)}／${l.dates}天，${signed(l.meanDiff)} |`);
  }
  out.push('',
    '高换手、明显偏离均线或低开时，把股价、失效参考价和按该价格估算的损失并排记录。月末复查触发组是否仍弱于同日可比较股票。均值对少数大涨跌敏感，可用日差中位数和落后天数交叉核对。多个条件可能落在同一只股票上，彼此的差值不能直接相加。',
    '',
    `股强指个股过去五日收益高于行业，板强指行业同期高于沪深300。五日双强与双弱能同日配对的情况仅 ${strength.dates} 天，早晚阶段优势换向。已有板块领涨、站上均线或放量这几项，仍要逐项核验同板块有多少股票跟涨、买价距失效位多远。`,
    '',
    '## 各个信号覆盖了多少交易',
    '',
    '下表每格依次给出有效五日行情轮数、该组轮数、此后五日个股跑赢同行的平均百分点。五日窗口从首买日收盘开始。买单可以比该日收盘价高或低，整轮盈亏还取决于后续仓位和卖价。',
    '',
    '| 买前信号 | 全期（有效／分组，均值） | 截至2025年底 | 2026年内开平 |',
    '|---|---:|---:|---:|');
  const displayNames=['换手率 <2%','换手率 2% 至 <5%','换手率 5% 至 <10%','换手率 ≥10%','前收盘高于 MA20 的 0% 至 <5%','前收盘高于 MA20 的 5% 至 <15%','前收盘高于 MA20 至少15%','开盘较参考昨收跌逾1%','大盘、行业、个股均在各自 MA5 上方','大盘反弹窗口内股、板双领涨','大盘反弹窗口内股、板均落后'];
  for(const [i,[key,name]] of selected.entries()) {
    const cells=periods.map(v=>{
      const g=v.groups[key][name],s=g?.entryNextVsIndustry5;
      return s?`${s.n}／${g.n}，${signed(s.mean)}`:'—';
    });
    out.push('| '+displayNames[i]+' | '+cells.join(' | ')+' |');
  }
  out.push('',
    '反弹窗口的判定只看到买入前一日。在最近20个交易日内，沪深300从高点最大回撤至少3%，低点在最近1至5个交易日前，并从低点回升至少1%。股、板、大盘都沿同一低点比较。有限样本内，使用“此前跌幅大且已反弹”作为独立筛选条件仍缺少验证。',
    '',
    '## 这段亏损里有多少是追涨',
    '',
    `2026年新开且已清仓 ${current.n} 轮。按买前五个完整交易日个股涨跌分档后，比较各组的整轮实际毛盈亏。`,
    '',
    '| 买前五日涨幅 | 全期轮数 | 2026年内开平轮数 | 2026年内开平毛盈亏（元） |',
    '|---|---:|---:|---:|'
  );
  const momentum=['跌超过5%','跌0至5%','涨0至5%','涨5至20%','涨至少20%'];
  const momentumDisplay=['低于 −5%','−5% 至 <0%','0% 至 <5%','5% 至 <20%','≥20%'];
  for(const [i,name] of momentum.entries()) {
    const f=full.groups.preStock5[name],l=late.groups.preStock5[name];
    out.push(`| ${momentumDisplay[i]} | ${f.n} | ${l.n} | ${signed(l.pnl,0)} |`);
  }
  const lowFill=late.groups.entryRangePct['下四分位'];
  const sold=total.exitFillToNext5, future=current.exitFillToNext5, joint=total.postSaleJoint;
  out.push('',
    `另按首买成交价在当日最高与最低之间的位置划分。2026年开平的交易中，${lowFill.n} 轮买在当日振幅最低四分之一，整轮合计 ${signed(lowFill.pnl,0)} 元。下单时当天最高、最低尚未定型，这项只适合事后评价成交位置。`,
    '',
    '## 卖出后是否经常涨回来',
    '',
    '| 从哪个价格比较 | 有效轮数 | 涨幅或超额中位数 | 大于零的占比 |',
    '|---|---:|---:|---:|');
  for(const [key,title,unit] of [
    ['exitFillToNext1','清仓实际均价至下一日收盘','%'],['exitFillToNext5','清仓实际均价至第五日收盘','%'],
    ['exitNextVsIndex5','清仓日收盘至第五日，对沪深300',' 个百分点'],['exitNextVsIndustry5','清仓日收盘至第五日，对同行',' 个百分点']]) {
    const stat=total[key];
    out.push(`| ${title} | ${stat.n} | ${signed(stat.median)}${unit} | ${num(stat.positivePct,1)}% |`);
  }
  out.push('',
    `全期从实际卖价到第五日收盘，中位数 ${signed(sold.median)}%，2026年内开平 ${future.n} 个有效样本中为 ${signed(future.median)}%。${joint.n} 个同时有同行和沪深300参照的样本里，有 ${joint.aboveSaleAndBoth} 轮第五日股价高于卖价，同时从清仓日收盘起跑赢两项参照。另有 ${joint.belowSaleAndBoth} 轮第五日股价低于卖价，且跑输两项参照。先单独回看前一组的交易理由，统一延后所有卖单缺少记录支持。`,
    '',
    '## 建议写进交易日志的四列',
    '',
    '| 记录时点 | 记录什么 | 用哪项结果检查 |',
    '|---|---|---|',
    '| 首买前 | 个股前日换手率、前收盘偏离 MA20 的百分比、可交易时的开盘缺口 | 每月同日配对，比较五日行业超额、中位差和有效交易日数 |',
    '| 首买前 | 个股相对行业、行业相对沪深300的五日涨幅差，以及行业上涨家数占比 | 分开检查两层。观察个股超额是否来自板块普涨之外的独立表现 |',
    '| 每次下单与实际成交 | 预定买卖价、失效价、股数和实际成交均价，有条件时补记成交时刻及当时行情 | 买入前计算股数乘以“拟买价减失效价”，收盘后另记成交相对全天均价偏差 |',
    '| 清仓后第1、5日 | 清仓价到后续收盘涨跌，以及清仓日收盘起的行业、指数超额 | 区分仅次日反弹、随市场普涨、持续独立跑赢三种情形 |',
    '',
    `**计算边界**　总样本含期初至2025年末已清仓 ${all(early).n} 轮，2026年内开平 ${current.n} 轮，另 ${total.n-all(early).n-current.n} 轮跨年。板块使用2026-11-30行业名册按日回看，剔除本股并给其他股票等权。分类变动、退市和停牌影响可比性。同行不足3只、行业当日报价覆盖不足三分之二或连续行情缺失的窗口均记为空。相同股票可以在不同日期重复交易，五日观察窗可以重叠。股票选择和仓位均来自一个账户，分组差异可能也来自风格、波动率或重复交易，尚未观察到未买股票的同期备选名单。成交记录缺少盘中时间，无法重建下单前五分钟走势或证明主动买卖。失效价是预算的参考，跳空等情况可能使实际成交价偏离。`,
    '',
    '原始核验表见同目录 entry-exit-observations.json（逐轮）与 entry-exit-summary.json（分组、独立日期及等权统计）。'
  );
  return out.join('\n')+'\n';
}
